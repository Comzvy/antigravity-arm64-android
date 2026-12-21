package com.agy.ai;

import android.content.Context;
import android.os.Looper;
import android.util.Log;

import com.agy.core.CoreRuntimeState;
import com.agy.net.TcpKeepAlive;
import com.agy.oauth.GoogleAccountManager;
import com.agy.oauth.GoogleAccountPool;
import com.agy.remote.RemoteAuthClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Local CloudCode reverse proxy ({@code http://127.0.0.1:<gwPort>/cloudcode/*}) that:
 * 1. Injects the currently active Google Account's OAuth token and {@code cloudaicompanionProject}
 *    so switching Google accounts takes effect immediately without restarting {@code language_server}.
 * 2. Coexists with Custom API Key (BYOK) models by injecting them into
 *    {@code /v1internal:fetchAvailableModels} and translating {@code generateContent}/{@code streamGenerateContent}
 *    requests to OpenAI / Anthropic / GenAI upstreams with full auto-failover.
 */
public final class CloudCodeHybridProxy {

    static final String LOCAL_HF_PROFILE_ID = "local-huggingface";

    public interface LocalModelLoader {
        boolean ensureLoaded(Context context, String modelId, int timeoutMs);

        default void beginRequest() {
        }

        default void endRequest() {
        }

        default int getEffectiveContextTokens(String modelId) {
            return 0;
        }
    }

    static boolean isManagedLocalProfile(AiProfileStore.ProfileSpec spec) {
        if (spec == null) return false;
        if (LOCAL_HF_PROFILE_ID.equals(spec.id)) return true;
        return spec.rawJson != null && spec.rawJson.optBoolean("managedLocalLlm", false);
    }

    static boolean isManagedLocalProfileJson(JSONObject profileJson) {
        if (profileJson == null) return false;
        if (LOCAL_HF_PROFILE_ID.equals(profileJson.optString("id", ""))) return true;
        return profileJson.optBoolean("managedLocalLlm", false);
    }

    static boolean isLocalProfile(AiProfileStore.ProfileSpec spec) {
        if (spec == null) return false;
        return isManagedLocalProfile(spec) || AiModelManager.isLoopbackBaseUrl(spec.baseUrl);
    }

    static boolean shouldCompactLocalPrompt(AiProfileStore.ProfileSpec spec) {
        if (spec == null) return false;
        if (spec.rawJson != null && spec.rawJson.has("compactLocalPrompt")) {
            return spec.rawJson.optBoolean("compactLocalPrompt", false);
        }
        return LOCAL_HF_PROFILE_ID.equals(spec.id);
    }

    static int resolveMaxLocalTools(AiProfileStore.ProfileSpec spec) {
        int configured = (spec != null && spec.rawJson != null)
                ? spec.rawJson.optInt("maxLocalTools", 0)
                : 0;
        return configured > 0 ? Math.max(4, configured) : 24;
    }

    static final class ContextOverflowInfo {
        final int nCtx;
        final int nPromptTokens;

        ContextOverflowInfo(int nCtx, int nPromptTokens) {
            this.nCtx = nCtx;
            this.nPromptTokens = nPromptTokens;
        }
    }

    static ContextOverflowInfo parseContextOverflowError(int httpStatus, String errBody) {
        if (httpStatus != 400 || errBody == null || errBody.isEmpty()) {
            return null;
        }
        String lower = errBody.toLowerCase(Locale.US);
        if (!lower.contains("exceed_context_size_error")
                && !lower.contains("exceeds the available context size")) {
            return null;
        }
        int nCtx = 0;
        int nPrompt = 0;
        try {
            JSONObject obj = new JSONObject(errBody);
            JSONObject err = obj.optJSONObject("error");
            JSONObject src = err != null ? err : obj;
            nCtx = src.optInt("n_ctx", obj.optInt("n_ctx", 0));
            nPrompt = src.optInt("n_prompt_tokens", obj.optInt("n_prompt_tokens", 0));
        } catch (Exception ignored) {
        }
        if (nCtx <= 0) {
            nCtx = parseIntAfterMarker(lower, "available context size (");
        }
        if (nPrompt <= 0) {
            nPrompt = parseIntAfterMarker(lower, "request (");
        }
        return new ContextOverflowInfo(nCtx, nPrompt);
    }

    private static int parseIntAfterMarker(String text, String marker) {
        int idx = text.indexOf(marker);
        if (idx < 0) return 0;
        int start = idx + marker.length();
        int end = start;
        while (end < text.length() && Character.isDigit(text.charAt(end))) {
            end++;
        }
        if (end <= start) return 0;
        try {
            return Integer.parseInt(text.substring(start, end));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static int computeTighterRetryContextBudget(ContextOverflowInfo info, int previousCtx) {
        int baseCtx = (info != null && info.nCtx > 0)
                ? info.nCtx
                : (previousCtx > 0 ? previousCtx : 4096);
        int tightened = (int) (baseCtx * 0.72);
        if (previousCtx > 0 && tightened >= previousCtx) {
            tightened = previousCtx / 2;
        }
        if (info != null && info.nCtx > 0 && info.nPromptTokens > info.nCtx) {
            int ratioTarget = (int) (((long) info.nCtx * (long) info.nCtx * 75L)
                    / (100L * (long) info.nPromptTokens));
            if (ratioTarget > 0 && ratioTarget < tightened) {
                tightened = ratioTarget;
            }
        }
        int upperCap = Math.max(1024, baseCtx - 256);
        return Math.max(1024, Math.min(tightened, upperCap));
    }

    private static volatile LocalModelLoader localModelLoader;

    public static void setLocalModelLoader(LocalModelLoader loader) {
        localModelLoader = loader;
    }

    static LocalModelLoader getLocalModelLoader() {
        return localModelLoader;
    }

    private static final String TAG = "CloudCodeHybridProxy";
    static final int CONNECT_TIMEOUT_MS = 15_000;
    /** 5-minute per-read timeout for SSE streams (paired with 30s kernel TCP keepalive probes). */
    static final int STREAM_READ_TIMEOUT_MS = 300_000;
    /** 5-minute read timeout for non-streaming model inference RPCs. */
    static final int GENERATE_READ_TIMEOUT_MS = 300_000;
    /** 60-second read timeout for metadata/control RPCs (loadCodeAssist, fetchAvailableModels, countTokens). */
    static final int NON_STREAM_READ_TIMEOUT_MS = 60_000;
    /** Idle seconds before kernel sends first TCP keepalive probe (Android default is 7200s). */
    static final int TCP_KEEPIDLE_SEC = TcpKeepAlive.TCP_KEEPIDLE_SEC;
    /** Seconds between unacknowledged TCP keepalive probes. */
    static final int TCP_KEEPINTVL_SEC = TcpKeepAlive.TCP_KEEPINTVL_SEC;
    /** Unacknowledged TCP keepalive probes before failing a dead half-open peer (~60s total). */
    static final int TCP_KEEPCNT_PROBES = TcpKeepAlive.TCP_KEEPCNT_PROBES;
    /** Linux TCP_USER_TIMEOUT in milliseconds (caps unacked retransmission/probe stall at 60s). */
    static final int TCP_USER_TIMEOUT_MS = TcpKeepAlive.TCP_USER_TIMEOUT_MS;
    public static final String DEFAULT_CLOUDCODE_URL = "https://daily-cloudcode-pa.googleapis.com";
    private static final String[] CLOUDCODE_HOSTS = new String[]{
            DEFAULT_CLOUDCODE_URL,
            "https://cloudcode-pa.googleapis.com"
    };
    private static final long TOKEN_REFRESH_MARGIN_MS = 60_000L;
    private static final long PROJECT_CACHE_TTL_MS = 10 * 60_000L;
    /**
     * Hard cap on decompressed (gunzipped) upstream/request body bytes, mirroring the shipped
     * {@code byok-proxy.mjs} {@code maxOutputLength} semantics. Prevents a tiny hostile gzip body
     * (e.g. ~64 KiB of zero bytes) from expanding into an unbounded heap allocation.
     */
    static final int MAX_DECOMPRESSED_BYTES = 64 * 1024 * 1024;

    private static final ConcurrentHashMap<String, CachedAccountAuth> ACCOUNT_CACHE =
            new ConcurrentHashMap<>();
    private static final Object AUTH_REFRESH_LOCK = new Object();
    private static final Object CLOUD_CODE_URL_LOCK = new Object();
    private static final AtomicInteger PROXY_EPOCH = new AtomicInteger(0);
    private static volatile String switchedAccountOverrideId = null;
    private static volatile boolean coreRoutedThroughProxy = false;
    /**
     * Orchestrator routing state is kept per request mode. Local sessions (core routed through the
     * Android proxy) and strict-OAuth-passthrough sessions (Remote Desktop LAN bridge) each have
     * their own slot, so a catalog fetched on one path can never corrupt the other's routing.
     */
    private static final OrchestratorRoutingState LOCAL_ORCHESTRATOR_STATE = new OrchestratorRoutingState();
    private static final OrchestratorRoutingState STRICT_ORCHESTRATOR_STATE = new OrchestratorRoutingState();

    /** Per-mode orchestrator catalog facts (see {@link #orchestratorStateFor(boolean)}). */
    static final class OrchestratorRoutingState {
        volatile boolean hasNativeEnabledOrchestrator = false;
        volatile String syntheticOrchestratorFallbackModel = null;
    }

    private static OrchestratorRoutingState orchestratorStateFor(boolean strictOAuthPassthrough) {
        return strictOAuthPassthrough ? STRICT_ORCHESTRATOR_STATE : LOCAL_ORCHESTRATOR_STATE;
    }

    private static boolean isOrchestratorModelKey(String k) {
        return "gemini-pro-coordinator".equals(k)
                || "gemini-pro-orchestrator".equals(k)
                || (k != null && k.startsWith("gemini-pro-orchestrator-"));
    }

    /**
     * Returns true when a catalog model entry reports an exhausted quota with no past reset.
     * Mirrors isCatalogQuotaExhausted() in the JS BYOK proxies so all three implementations
     * agree on when a native Google Orchestrator/model should stop counting as usable.
     */
    static boolean isCatalogQuotaExhausted(JSONObject entry, long nowMs) {
        if (entry == null) return false;
        JSONObject quota = entry.optJSONObject("quotaInfo");
        if (quota == null) return false;
        double rem = quota.optDouble("remainingFraction", Double.NaN);
        if (Double.isNaN(rem) || rem > 0.0) return false;
        long resetMs = parseCatalogResetTimeMs(quota.opt("resetTime"));
        return !(resetMs > 0L && resetMs <= nowMs);
    }

    private static long parseCatalogResetTimeMs(Object rt) {
        if (rt == null) return 0L;
        if (rt instanceof JSONObject) {
            JSONObject t = (JSONObject) rt;
            double sec = t.optDouble("seconds", 0.0);
            double nanos = t.optDouble("nanos", 0.0);
            if (Double.isFinite(sec) && sec > 0.0) {
                return (long) (sec * 1000.0) + (long) (nanos / 1e6);
            }
            return 0L;
        }
        if (rt instanceof Number) {
            double d = ((Number) rt).doubleValue();
            if (!Double.isFinite(d) || d <= 0.0) return 0L;
            return d > 1e12 ? (long) d : (long) (d * 1000.0);
        }
        if (rt instanceof String) {
            String s = ((String) rt).trim();
            if (s.isEmpty()) return 0L;
            try {
                double d = Double.parseDouble(s);
                if (Double.isFinite(d) && d > 0.0) {
                    return d > 1e12 ? (long) d : (long) (d * 1000.0);
                }
            } catch (NumberFormatException ignored) {
            }
            try {
                return parseCatalogIsoTimeMs(s, "yyyy-MM-dd'T'HH:mm:ss'Z'");
            } catch (Exception ignored) {
            }
            try {
                return parseCatalogIsoTimeMs(s, "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");
            } catch (Exception ignored) {
            }
            try {
                return parseCatalogIsoTimeMs(s, "yyyy-MM-dd'T'HH:mm:ssXXX");
            } catch (Exception ignored) {
            }
            try {
                return parseCatalogIsoTimeMs(s, "yyyy-MM-dd'T'HH:mm:ss.SSSXXX");
            } catch (Exception ignored) {
            }
        }
        return 0L;
    }

    private static long parseCatalogIsoTimeMs(String s, String pattern) throws Exception {
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(pattern, Locale.US);
        fmt.setLenient(false);
        fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return fmt.parse(s).getTime();
    }
    private static volatile SSLSocketFactory loopbackSslFactory;
    private static volatile SSLSocketFactory keepAliveSslFactory;
    private static volatile long lastCatalogInvalidationMs = 0L;

    private static final class CachedAccountAuth {
        String accessToken = "";
        long expiryMs = 0L;
        String projectId = "";
        long projectFetchedAtMs = 0L;
    }

    private CloudCodeHybridProxy() {
    }

    /** Outcome of a runtime {@code SetCloudCodeURL} routing transition / cache invalidation. */
    public enum TransitionResult {
        /** Running core is confirmed on the desired Direct/Proxy endpoint (or already unpinned direct). */
        APPLIED,
        /** Core is currently stopped/restarting or changed {@code readyGeneration}; no restart fallback needed. */
        SKIPPED_CORE_RESTARTING,
        /** Core stayed on the same generation, but the {@code SetCloudCodeURL} RPC failed. */
        RPC_FAILED
    }

    /** Clears any seamless-switch account override (called when core launches or restarts). */
    public static void clearSwitchedAccountOverride() {
        synchronized (CLOUD_CODE_URL_LOCK) {
            switchedAccountOverrideId = null;
            coreRoutedThroughProxy = false;
        }
        ACCOUNT_CACHE.clear();
    }

    /** True while a seamless Google account-switch override is active for the current core lifetime. */
    public static boolean hasSwitchedAccountOverride() {
        String id = switchedAccountOverrideId;
        return id != null && !id.isEmpty();
    }

    /** Records whether the running {@code language_server} is currently pointed at the local proxy. */
    public static void setCoreRoutedThroughProxy(boolean routedThroughProxy) {
        synchronized (CLOUD_CODE_URL_LOCK) {
            coreRoutedThroughProxy = routedThroughProxy;
        }
    }

    /** True when the running {@code language_server} is currently routed through {@code /cloudcode}. */
    public static boolean isCoreRoutedThroughProxy() {
        synchronized (CLOUD_CODE_URL_LOCK) {
            return coreRoutedThroughProxy;
        }
    }

    /**
     * Atomically evaluates whether a newly launching {@code language_server} should route
     * CloudCode traffic through the local proxy and records {@link #coreRoutedThroughProxy}
     * under {@link #CLOUD_CODE_URL_LOCK}, ensuring CLI args and env vars share one decision.
     */
    public static boolean resolveAndRecordLaunchProxyMode(Context context) {
        synchronized (CLOUD_CODE_URL_LOCK) {
            boolean useLocalProxy = AiModelManager.shouldUseLocalCloudCodeProxy(
                    context, hasSwitchedAccountOverride());
            coreRoutedThroughProxy = useLocalProxy;
            return useLocalProxy;
        }
    }

    /**
     * Resolves the effective {@code Authorization} header for an upstream Google request.
     * When {@code overrideAccessToken} is non-empty (after a seamless account switch), it overrides
     * the incoming header; otherwise {@code language_server}'s own {@code Authorization} header
     * is preserved verbatim.
     */
    public static String resolveEffectiveAuthorizationHeader(String incomingAuthHeader,
                                                             String overrideAccessToken) {
        return resolveEffectiveAuthorizationHeader(incomingAuthHeader, overrideAccessToken, false);
    }

    /**
     * Resolves the effective {@code Authorization} header for an upstream Google request.
     * When {@code strictOAuthPassthrough == true} (e.g. Remote Desktop LAN bridge), Desktop's
     * incoming {@code Authorization} header is ALWAYS preserved verbatim and Android's
     * {@code overrideAccessToken} is never applied.
     */
    public static String resolveEffectiveAuthorizationHeader(String incomingAuthHeader,
                                                             String overrideAccessToken,
                                                             boolean strictOAuthPassthrough) {
        if (!strictOAuthPassthrough && overrideAccessToken != null && !overrideAccessToken.trim().isEmpty()) {
            return "Bearer " + overrideAccessToken.trim();
        }
        return incomingAuthHeader != null ? incomingAuthHeader.trim() : "";
    }

    static boolean shouldApplySwitchedAccountOverride(boolean strictOAuthPassthrough, String overrideId) {
        return !strictOAuthPassthrough && overrideId != null && !overrideId.isEmpty();
    }

    static boolean shouldCacheLoadCodeAssistProject(boolean strictOAuthPassthrough,
                                                    boolean isLoadCodeAssist,
                                                    boolean hasActiveAccount) {
        return !strictOAuthPassthrough && isLoadCodeAssist && hasActiveAccount;
    }

    static boolean setSwitchedAccountOverrideIfCoreRunning(String accountId) {
        synchronized (CLOUD_CODE_URL_LOCK) {
            if (CoreRuntimeState.serverUrl == null || CoreRuntimeState.restarting) {
                return false;
            }
            switchedAccountOverrideId = accountId;
            return true;
        }
    }

    /**
     * Called when the active Google account is switched seamlessly.
     * Pre-warms the new account's access token & project ID, then tells {@code language_server}
     * to route through {@code /cloudcode} and clear its in-memory caches via {@code SetCloudCodeURL}.
     *
     * @return {@link TransitionResult#APPLIED} if the running core switched seamlessly (or an async
     *         main-thread transition was scheduled with automatic restart fallback),
     *         {@link TransitionResult#SKIPPED_CORE_RESTARTING} if the core is already restarting, or
     *         {@link TransitionResult#RPC_FAILED} if a synchronous {@code SetCloudCodeURL} call failed.
     */
    public static TransitionResult onActiveAccountSwitched(final Context context,
                                                           final GoogleAccountPool.AccountEntry target) {
        if (context == null || target == null) {
            return TransitionResult.SKIPPED_CORE_RESTARTING;
        }
        final Context app = context.getApplicationContext();

        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (CoreRuntimeState.serverUrl == null || CoreRuntimeState.restarting) {
                return TransitionResult.SKIPPED_CORE_RESTARTING;
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    if (!setSwitchedAccountOverrideIfCoreRunning(target.id)) {
                        return;
                    }
                    prewarmSwitchedAccount(app, target);
                    TransitionResult res = invalidateCoreCaches(app);
                    if (shouldRestartCoreAfterFailedTransition(app, res)) {
                        Log.w(TAG, "Direct->Proxy switch failed during account switch; restarting core");
                        com.agy.core.CoreServerService.restartCore(app);
                    } else if (res == TransitionResult.RPC_FAILED) {
                        Log.w(TAG, "Proxy->Proxy SetCloudCodeURL cache invalidation RPC failed during account switch");
                    }
                }
            }, "AgyAccountSwitchWarm").start();
            return TransitionResult.APPLIED;
        }
        if (!setSwitchedAccountOverrideIfCoreRunning(target.id)) {
            return TransitionResult.SKIPPED_CORE_RESTARTING;
        }
        prewarmSwitchedAccount(app, target);
        return invalidateCoreCaches(app);
    }

    private static void prewarmSwitchedAccount(Context app, GoogleAccountPool.AccountEntry target) {
        try {
            String token = resolveAccessToken(app, target, false);
            if (token != null && !token.isEmpty()) {
                resolveProjectId(app, target.id, token);
            }
        } catch (Exception e) {
            Log.w(TAG, "Pre-warm on account switch warning: " + e.getMessage());
        }
    }

    /**
     * Returns {@code true} only when a {@code SetCloudCodeURL} RPC genuinely failed on a running
     * core ({@link TransitionResult#RPC_FAILED}) and left it on the wrong Direct/Proxy routing mode.
     * Never returns {@code true} for {@link TransitionResult#SKIPPED_CORE_RESTARTING}.
     */
    public static boolean shouldRestartCoreAfterFailedTransition(TransitionResult result,
                                                                 boolean wantProxy,
                                                                 boolean currentlyProxied) {
        return result == TransitionResult.RPC_FAILED && (wantProxy != currentlyProxied);
    }

    /**
     * Re-reads the latest desired and current Direct/Proxy routing state under
     * {@link #CLOUD_CODE_URL_LOCK} to decide whether a {@link TransitionResult#RPC_FAILED}
     * transition requires restarting the core.
     */
    public static boolean shouldRestartCoreAfterFailedTransition(Context context,
                                                                 TransitionResult result) {
        if (context == null || result != TransitionResult.RPC_FAILED) {
            return false;
        }
        Context app = context.getApplicationContext();
        synchronized (CLOUD_CODE_URL_LOCK) {
            if (CoreRuntimeState.serverUrl == null || CoreRuntimeState.restarting) {
                return false;
            }
            boolean wantProxy = AiModelManager.shouldUseLocalCloudCodeProxy(
                    app, hasSwitchedAccountOverride());
            return shouldRestartCoreAfterFailedTransition(result, wantProxy, coreRoutedThroughProxy);
        }
    }

    /** Backward-compatible boolean overload for {@link #shouldRestartCoreAfterFailedTransition(TransitionResult, boolean, boolean)}. */
    public static boolean shouldRestartCoreAfterFailedTransition(boolean transitionSucceeded,
                                                                 boolean wantProxy,
                                                                 boolean currentlyProxied) {
        return shouldRestartCoreAfterFailedTransition(
                transitionSucceeded ? TransitionResult.APPLIED : TransitionResult.RPC_FAILED,
                wantProxy,
                currentlyProxied);
    }

    /** Functional hook for resolving latest routing target inside {@link #CLOUD_CODE_URL_LOCK} (unit-testable). */
    interface RuntimeTransitionStateProvider {
        boolean shouldUseLocalProxy();
        int resolveGatewayPort();
    }

    /** Functional hook for posting a {@code SetCloudCodeURL} request (unit-testable). */
    interface CloudCodeUrlPoster {
        boolean post(int port, String csrf, String cloudCodeUrl, boolean wantProxy);
    }

    /**
     * Resolves the target URL for runtime {@code SetCloudCodeURL} transitions:
     * returns a fresh local proxy epoch URL when proxy routing is needed, returns the primary
     * Google CloudCode HTTPS endpoint when returning from proxy to direct HTTP/2 mode, or returns
     * {@code null} when the running core is already in unpinned direct Google mode (no-op).
     */
    static String resolveRuntimeCloudCodeUrl(boolean wantProxy,
                                             boolean currentlyProxied,
                                             int gwPort,
                                             int nextEpoch) {
        if (wantProxy) {
            return "http://127.0.0.1:" + gwPort + "/cloudcode/s" + nextEpoch;
        }
        return currentlyProxied ? CLOUDCODE_HOSTS[0] : null;
    }

    /**
     * Serializes runtime {@code SetCloudCodeURL} transitions under {@link #CLOUD_CODE_URL_LOCK}.
     * Reads {@code serverUrl}, {@code httpsPort}, {@code csrfToken}, {@code readyGeneration},
     * desired proxy mode, and gateway port INSIDE the lock so concurrent toggles always apply the
     * latest state instead of a stale pre-lock snapshot, and verifies {@code readyGeneration}
     * both before and after the RPC so a core restart never gets clobbered.
     */
    static TransitionResult applyRuntimeCloudCodeTransition(RuntimeTransitionStateProvider stateProvider,
                                                            CloudCodeUrlPoster poster) {
        if (stateProvider == null || poster == null) {
            return TransitionResult.RPC_FAILED;
        }
        synchronized (CLOUD_CODE_URL_LOCK) {
            final String serverUrlBefore = CoreRuntimeState.serverUrl;
            final int port = CoreRuntimeState.httpsPort;
            final String csrf = CoreRuntimeState.csrfToken;
            final int genBefore = CoreRuntimeState.readyGeneration;
            if (serverUrlBefore == null || CoreRuntimeState.restarting
                    || port <= 0 || csrf == null || csrf.isEmpty()) {
                return TransitionResult.SKIPPED_CORE_RESTARTING;
            }
            final boolean wantProxy = stateProvider.shouldUseLocalProxy();
            final boolean currentlyProxied = coreRoutedThroughProxy;
            if (!wantProxy && !currentlyProxied) {
                return TransitionResult.APPLIED;
            }
            final int gwPort = stateProvider.resolveGatewayPort();
            final int nextEpoch = wantProxy ? PROXY_EPOCH.incrementAndGet() : 0;
            final String cloudCodeUrl = resolveRuntimeCloudCodeUrl(wantProxy, currentlyProxied, gwPort, nextEpoch);
            if (cloudCodeUrl == null) {
                return TransitionResult.APPLIED;
            }
            boolean ok = poster.post(port, csrf, cloudCodeUrl, wantProxy);
            if (CoreRuntimeState.serverUrl == null
                    || CoreRuntimeState.restarting
                    || CoreRuntimeState.readyGeneration != genBefore) {
                return TransitionResult.SKIPPED_CORE_RESTARTING;
            }
            if (!ok) {
                return TransitionResult.RPC_FAILED;
            }
            coreRoutedThroughProxy = wantProxy;
            return TransitionResult.APPLIED;
        }
    }

    /**
     * Calls {@code SetCloudCodeURL} on the local {@code language_server} so it invokes
     * {@code CodeAssistClient.ClearCaches()} and immediately switches between direct Google
     * HTTP/2 and local {@code /cloudcode} proxy routing without restarting the core.
     */
    public static TransitionResult invalidateCoreCaches(Context context) {
        if (context == null) {
            return TransitionResult.SKIPPED_CORE_RESTARTING;
        }
        final Context app = context.getApplicationContext();
        return applyRuntimeCloudCodeTransition(
                new RuntimeTransitionStateProvider() {
                    @Override
                    public boolean shouldUseLocalProxy() {
                        return AiModelManager.shouldUseLocalCloudCodeProxy(app, hasSwitchedAccountOverride());
                    }

                    @Override
                    public int resolveGatewayPort() {
                        return AiModelManager.resolveGatewayPort(app);
                    }
                },
                new CloudCodeUrlPoster() {
                    @Override
                    public boolean post(int port, String csrf, String cloudCodeUrl, boolean wantProxy) {
                        return postSetCloudCodeUrl(app, port, csrf, cloudCodeUrl, wantProxy);
                    }
                });
    }

    private static boolean postSetCloudCodeUrl(Context context, int port, String csrf,
                                               String cloudCodeUrl, boolean wantProxy) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:" + port
                    + "/exa.language_server_pb.LanguageServerService/SetCloudCodeURL");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(5000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Connect-Protocol-Version", "1");
            conn.setRequestProperty("X-Codeium-Csrf-Token", csrf);

            JSONObject body = new JSONObject();
            body.put("url", cloudCodeUrl);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }
            int code = conn.getResponseCode();
            logInfo("SetCloudCodeURL (" + (wantProxy ? "proxy" : "direct") + ") -> HTTP " + code);
            return code >= 200 && code < 300;
        } catch (Exception e) {
            logWarn("SetCloudCodeURL cache invalidation failed: " + e.getMessage());
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean postSetCloudCodeUrl(int port, String csrf, String cloudCodeUrl,
                                       boolean wantProxy, SSLSocketFactory sslFactory) {
        if (sslFactory == null) {
            logWarn("SetCloudCodeURL aborted: pinned SSLSocketFactory unavailable");
            return false;
        }
        HttpsURLConnection conn = null;
        try {
            URL url = new URL("https://127.0.0.1:" + port
                    + "/exa.language_server_pb.LanguageServerService/SetCloudCodeURL");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setSSLSocketFactory(sslFactory);
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(5000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Connect-Protocol-Version", "1");
            conn.setRequestProperty("X-Codeium-Csrf-Token", csrf);

            JSONObject body = new JSONObject();
            body.put("url", cloudCodeUrl);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }
            int code = conn.getResponseCode();
            logInfo("SetCloudCodeURL (" + (wantProxy ? "proxy" : "direct") + ") -> HTTP " + code);
            return code >= 200 && code < 300;
        } catch (Exception e) {
            logWarn("SetCloudCodeURL cache invalidation failed: " + e.getMessage());
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean isStreamingPath(String subPath) {
        if (subPath == null) {
            return false;
        }
        return subPath.contains("streamGenerateContent") || subPath.contains("streamProxyCommand");
    }

    static int resolveReadTimeoutMs(String subPath, boolean forceStream) {
        if (forceStream || isStreamingPath(subPath)) {
            return STREAM_READ_TIMEOUT_MS;
        }
        if (subPath != null && subPath.contains("generateContent")) {
            return GENERATE_READ_TIMEOUT_MS;
        }
        return NON_STREAM_READ_TIMEOUT_MS;
    }

    /**
     * OutputStream wrapper tracking whether response status/headers have started hitting
     * the client socket, preventing illegal mid-stream 502 injection or post-header failover.
     */
    static final class CommitTrackingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final AtomicBoolean committed = new AtomicBoolean(false);

        CommitTrackingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        boolean isCommitted() {
            return committed.get();
        }

        @Override
        public void write(int b) throws IOException {
            committed.set(true);
            delegate.write(b);
        }

        @Override
        public void write(byte[] b) throws IOException {
            if (b != null && b.length > 0) {
                committed.set(true);
            }
            delegate.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len > 0) {
                committed.set(true);
            }
            delegate.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    /**
     * Tracks chunk count, transferred bytes, total duration, and time since last upstream chunk
     * so mid-stream aborts and timeouts log actionable diagnostics.
     */
    static final class StreamMetrics {
        private final long startNanos;
        private volatile long lastActivityNanos;
        private final AtomicInteger chunks = new AtomicInteger(0);
        private final AtomicLong bytes = new AtomicLong(0L);

        StreamMetrics() {
            long now = System.nanoTime();
            this.startNanos = now;
            this.lastActivityNanos = now;
        }

        void markActivity() {
            this.lastActivityNanos = System.nanoTime();
        }

        void recordChunk(int byteCount) {
            if (byteCount > 0) {
                chunks.incrementAndGet();
                bytes.addAndGet(byteCount);
                lastActivityNanos = System.nanoTime();
            }
        }

        int getChunks() {
            return chunks.get();
        }

        long getBytes() {
            return bytes.get();
        }

        long getElapsedMs() {
            return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        }

        long getIdleMs() {
            return Math.max(0L, (System.nanoTime() - lastActivityNanos) / 1_000_000L);
        }

        String formatSummary(String subPath) {
            return "subPath=" + (subPath != null ? subPath : "")
                    + " chunks=" + chunks.get()
                    + " bytes=" + bytes.get()
                    + " elapsedMs=" + getElapsedMs()
                    + " idleMs=" + getIdleMs();
        }
    }

    /** Functional hook for setting integer socket options (unit-testable outside Android). */
    interface IntSockOptSetter extends TcpKeepAlive.IntSockOptSetter {
    }

    /**
     * Applies Linux TCP keepalive & user-timeout options via {@link TcpKeepAlive#applyLinuxOptions}.
     */
    static boolean applyLinuxTcpKeepAliveOptions(IntSockOptSetter setter) {
        return TcpKeepAlive.applyLinuxOptions(setter);
    }

    /**
     * Delegating SSLSocketFactory that enables TCP {@code SO_KEEPALIVE} and tunes kernel
     * {@code TCP_KEEPIDLE=30s}, {@code TCP_KEEPINTVL=10s}, {@code TCP_KEEPCNT=3}, and
     * {@code TCP_USER_TIMEOUT=60s} on every upstream socket so NAT middleboxes keep long
     * idle SSE streams alive and dead half-open peers fail within ~60s instead of 2 hours.
     */
    static final class KeepAliveSSLSocketFactory extends SSLSocketFactory {
        private static final AtomicBoolean LOGGED_TUNE_OUTCOME = new AtomicBoolean(false);
        private final SSLSocketFactory delegate;

        KeepAliveSSLSocketFactory(SSLSocketFactory delegate) {
            this.delegate = delegate;
        }

        private static boolean configure(Socket s) {
            if (s == null) {
                return false;
            }
            String mode = TcpKeepAlive.configureWithMode(s);
            if (TcpKeepAlive.MODE_ANDROID_OS.equals(mode)) {
                if (LOGGED_TUNE_OUTCOME.compareAndSet(false, true)) {
                    logInfo("Upstream TCP keepalive tuned via Os.setsockoptInt (idle="
                            + TCP_KEEPIDLE_SEC + "s, intvl=" + TCP_KEEPINTVL_SEC
                            + "s, cnt=" + TCP_KEEPCNT_PROBES
                            + ", userTimeout=" + TCP_USER_TIMEOUT_MS + "ms)");
                }
                return true;
            }
            if (TcpKeepAlive.MODE_JDK_EXTENDED.equals(mode)) {
                if (LOGGED_TUNE_OUTCOME.compareAndSet(false, true)) {
                    logInfo("Upstream TCP keepalive tuned via ExtendedSocketOptions (idle="
                            + TCP_KEEPIDLE_SEC + "s, intvl=" + TCP_KEEPINTVL_SEC
                            + "s, cnt=" + TCP_KEEPCNT_PROBES + ")");
                }
                return true;
            }
            if (TcpKeepAlive.getAndroidSdkInt() > 0 && s.isConnected()
                    && LOGGED_TUNE_OUTCOME.compareAndSet(false, true)) {
                logWarn("Upstream TCP keepalive kernel tuning unavailable; using SO_KEEPALIVE default only");
            }
            return false;
        }

        private static Socket configureAndReturn(Socket s) {
            configure(s);
            return s;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket() throws IOException {
            return configureAndReturn(delegate.createSocket());
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            boolean tuned = configure(s);
            Socket ssl = delegate.createSocket(s, host, port, autoClose);
            if (!tuned) {
                configure(ssl);
            } else if (ssl != null) {
                try {
                    ssl.setKeepAlive(true);
                } catch (Exception ignored) {
                }
            }
            return ssl;
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return configureAndReturn(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return configureAndReturn(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return configureAndReturn(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            return configureAndReturn(delegate.createSocket(address, port, localAddress, localPort));
        }
    }

    static SSLSocketFactory getKeepAliveSslFactory() {
        SSLSocketFactory cached = keepAliveSslFactory;
        if (cached != null) return cached;
        synchronized (CloudCodeHybridProxy.class) {
            if (keepAliveSslFactory != null) return keepAliveSslFactory;
            keepAliveSslFactory = new KeepAliveSSLSocketFactory(HttpsURLConnection.getDefaultSSLSocketFactory());
            return keepAliveSslFactory;
        }
    }

    static void applyKeepAliveSslFactory(HttpURLConnection conn) {
        if (conn instanceof HttpsURLConnection) {
            ((HttpsURLConnection) conn).setSSLSocketFactory(getKeepAliveSslFactory());
        }
    }

    /**
     * Watches the local client socket input stream for peer EOF/reset (e.g. when
     * {@code language_server} cancels an active stream) and invokes {@code onDisconnect}
     * to immediately abort the blocked upstream connection.
     */
    static final class ClientDisconnectWatcher {
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicBoolean disconnected = new AtomicBoolean(false);
        private final Thread thread;

        ClientDisconnectWatcher(final InputStream clientIn, final Runnable onDisconnect) {
            this.thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        while (active.get()) {
                            int b = clientIn.read();
                            if (b == -1) {
                                break;
                            }
                        }
                    } catch (IOException ignored) {
                    }
                    if (active.compareAndSet(true, false)) {
                        disconnected.set(true);
                        if (onDisconnect != null) {
                            try {
                                onDisconnect.run();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            }, "AgyProxyCancelWatch");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        boolean wasDisconnected() {
            return disconnected.get();
        }

        void stop() {
            active.set(false);
            thread.interrupt();
        }
    }

    interface UpstreamAttemptOpener<T> {
        T open(boolean forceFreshConnection) throws IOException;
    }

    static boolean isRetryablePreHeaderIoException(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (cur instanceof java.io.EOFException || cur instanceof java.net.SocketException) {
                return true;
            }
            if (cur instanceof javax.net.ssl.SSLException) {
                String msg = cur.getMessage();
                if (msg != null) {
                    String lower = msg.toLowerCase(Locale.US);
                    if (lower.contains("reset") || lower.contains("closed") || lower.contains("eof")
                            || lower.contains("broken pipe") || lower.contains("abort")) {
                        return true;
                    }
                }
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.US);
                if (lower.contains("connection reset") || lower.contains("unexpected end of stream")
                        || lower.contains("broken pipe") || lower.contains("connection abort")
                        || lower.contains("eof")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    static <T> T openWithPreHeaderRetry(UpstreamAttemptOpener<T> opener,
                                        AtomicBoolean cancelledFlag) throws IOException {
        try {
            return opener.open(false);
        } catch (IOException firstErr) {
            if ((cancelledFlag != null && cancelledFlag.get())
                    || !isRetryablePreHeaderIoException(firstErr)) {
                throw firstErr;
            }
            logWarn("Pre-header upstream I/O error (" + firstErr.getMessage()
                    + "); retrying once on a fresh connection");
            return opener.open(true);
        }
    }

    private static void logInfo(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logWarn(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    public static void handle(Context context,
                              String method,
                              String fullPath,
                              Map<String, String> headers,
                              byte[] rawBody,
                              Socket clientSock,
                              OutputStream clientOut) {
        handle(context, method, fullPath, headers, rawBody, clientSock, clientOut, false);
    }

    /**
     * Handles a {@code /cloudcode/*} HTTP request.
     *
     * @param strictOAuthPassthrough When {@code true} (used by the Remote Desktop LAN bridge),
     *                               NEVER applies Android's {@code switchedAccountOverrideId},
     *                               NEVER replaces Desktop's {@code Authorization: Bearer} header,
     *                               NEVER rewrites {@code cloudaicompanionProject}, and NEVER
     *                               mutates {@link #ACCOUNT_CACHE}.
     */
    public static void handle(Context context,
                              String method,
                              String fullPath,
                              Map<String, String> headers,
                              byte[] rawBody,
                              Socket clientSock,
                              OutputStream clientOut,
                              boolean strictOAuthPassthrough) {
        CommitTrackingOutputStream trackedOut = new CommitTrackingOutputStream(clientOut);
        final AtomicReference<HttpURLConnection> activeUpstream = new AtomicReference<>();
        final AtomicBoolean clientCancelled = new AtomicBoolean(false);
        final StreamMetrics streamMetrics = new StreamMetrics();
        String subPath = fullPath != null ? fullPath : "/";
        ClientDisconnectWatcher cancelWatcher = null;
        try {
            Context app = context != null && context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            subPath = subPath.startsWith("/cloudcode")
                    ? subPath.substring("/cloudcode".length())
                    : subPath;
            subPath = stripProxyEpochPrefix(subPath);
            if (subPath.isEmpty()) {
                subPath = "/";
            }

            if (isStreamingPath(subPath)) {
                if (clientSock != null) {
                    try {
                        clientSock.setSoTimeout(0);
                        clientSock.setKeepAlive(true);
                    } catch (Exception ignored) {
                    }
                    try {
                        cancelWatcher = new ClientDisconnectWatcher(clientSock.getInputStream(), new Runnable() {
                            @Override
                            public void run() {
                                clientCancelled.set(true);
                                HttpURLConnection c = activeUpstream.getAndSet(null);
                                if (c != null) {
                                    try {
                                        c.disconnect();
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                        });
                    } catch (Exception ignored) {
                    }
                }
            } else if (subPath.contains("generateContent") && clientSock != null) {
                try {
                    clientSock.setSoTimeout(GENERATE_READ_TIMEOUT_MS);
                } catch (Exception ignored) {
                }
            }

            byte[] plainBody = maybeGunzip(rawBody, headers);
            String bodyStr = plainBody != null && plainBody.length > 0
                    ? new String(plainBody, StandardCharsets.UTF_8)
                    : "";

            if (subPath.startsWith("/v1internal:fetchAvailableModels")) {
                handleFetchAvailableModels(app, method, subPath, headers, bodyStr, trackedOut,
                        activeUpstream, clientCancelled, strictOAuthPassthrough);
                return;
            }

            if (subPath.startsWith("/v1internal:streamGenerateContent")
                    || subPath.startsWith("/v1internal:generateContent")
                    || subPath.startsWith("/v1internal:countTokens")) {
                handleModelInference(app, method, subPath, headers, bodyStr, trackedOut,
                        activeUpstream, clientCancelled, streamMetrics, strictOAuthPassthrough);
                return;
            }

            forwardToGoogleUpstream(app, method, subPath, headers, bodyStr, true, trackedOut,
                    activeUpstream, clientCancelled, streamMetrics, strictOAuthPassthrough);
        } catch (DecompressedPayloadTooLargeException ptl) {
            if (!trackedOut.isCommitted()) {
                logWarn("CloudCode proxy payload too large (" + streamMetrics.formatSummary(subPath) + "): "
                        + ptl.getMessage());
                try {
                    writeHttpJsonError(trackedOut, 413, ptl.getMessage());
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            if (clientCancelled.get()) {
                logWarn("CloudCode stream cancelled by client (" + streamMetrics.formatSummary(subPath) + ")");
            } else if (!trackedOut.isCommitted()) {
                logWarn("CloudCode proxy error (" + streamMetrics.formatSummary(subPath) + "): "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
                try {
                    writeHttpJsonError(trackedOut, 502, "CloudCode proxy error: " + e.getMessage());
                } catch (Exception ignored) {
                }
            } else {
                // Headers already sent to language_server; never emit a second HTTP/1.1 502
                // status line into an open stream. Closing without 0\r\n\r\n signals clean EOF error.
                logWarn("CloudCode stream aborted after headers committed ("
                        + streamMetrics.formatSummary(subPath) + "): "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        } catch (OutOfMemoryError | StackOverflowError err) {
            logWarn("CloudCode proxy critical error (" + streamMetrics.formatSummary(subPath) + "): "
                    + err.getClass().getSimpleName() + ": " + err.getMessage());
            if (!trackedOut.isCommitted()) {
                try {
                    writeHttpJsonError(trackedOut, 503,
                            "CloudCode proxy resource limit exceeded: " + err.getClass().getSimpleName());
                } catch (Throwable ignored) {
                }
            }
        } finally {
            if (cancelWatcher != null) {
                cancelWatcher.stop();
            }
            activeUpstream.set(null);
        }
    }

    private static void handleFetchAvailableModels(Context app,
                                                   String method,
                                                   String subPath,
                                                   Map<String, String> headers,
                                                   String bodyStr,
                                                   OutputStream clientOut,
                                                   AtomicReference<HttpURLConnection> activeUpstream,
                                                   AtomicBoolean clientCancelled,
                                                   boolean strictOAuthPassthrough) throws Exception {
        UpstreamResponse resp = executeGoogleRequestWithRetry(app, method, subPath, headers, bodyStr,
                activeUpstream, clientCancelled, strictOAuthPassthrough);
        if (resp.status < 200 || resp.status >= 300) {
            writeRawResponseWithEncoding(clientOut, resp.status, resp.contentType, resp.contentEncoding, resp.bodyBytes);
            return;
        }

        byte[] plainResp = isGzipped(resp.contentEncoding) ? gunzip(resp.bodyBytes) : resp.bodyBytes;
        String jsonText = new String(plainResp, StandardCharsets.UTF_8);
        JSONObject root;
        try {
            root = new JSONObject(jsonText.isEmpty() ? "{}" : jsonText);
        } catch (Exception e) {
            writeRawResponse(clientOut, resp.status, "application/json; charset=utf-8", plainResp);
            return;
        }

        injectHybridModelsIntoCatalog(app, root, strictOAuthPassthrough);
        byte[] modified = root.toString().getBytes(StandardCharsets.UTF_8);
        writeRawResponse(clientOut, 200, "application/json; charset=utf-8", modified);
    }

    private static void injectHybridModelsIntoCatalog(Context app,
                                                     JSONObject root,
                                                     boolean strictOAuthPassthrough) {
        final OrchestratorRoutingState orchState = orchestratorStateFor(strictOAuthPassthrough);
        try {
            AiModelManager.ensureHealthLoaded(app);
            JSONObject cfg = AiModelManager.getConfig(app);
            // In strict OAuth passthrough (Remote Desktop LAN) the Desktop UI must always see the
            // Android BYOK models, regardless of this device's local `enabled` flag.
            if (!strictOAuthPassthrough && !cfg.optBoolean("enabled", false)) {
                return;
            }

            JSONObject modelsObj = root.optJSONObject("models");
            if (modelsObj == null) {
                modelsObj = new JSONObject();
                root.put("models", modelsObj);
            }

            java.util.Set<String> sortedIds = new java.util.HashSet<>();
            JSONArray preSorts = root.optJSONArray("agentModelSorts");
            if (preSorts != null) {
                for (int si = 0; si < preSorts.length(); si++) {
                    JSONObject sObj = preSorts.optJSONObject(si);
                    if (sObj == null) continue;
                    JSONArray sGroups = sObj.optJSONArray("groups");
                    if (sGroups == null) continue;
                    for (int gi = 0; gi < sGroups.length(); gi++) {
                        JSONObject gObj = sGroups.optJSONObject(gi);
                        if (gObj == null) continue;
                        JSONArray gMids = gObj.optJSONArray("modelIds");
                        if (gMids == null) continue;
                        for (int mi = 0; mi < gMids.length(); mi++) {
                            String mid = gMids.optString(mi, "").trim();
                            if (!mid.isEmpty()) {
                                sortedIds.add(mid);
                            }
                        }
                    }
                }
            }

            long nowMs = System.currentTimeMillis();
            boolean hasEnabledOrchestrator = false;
            boolean hadNativeOrchestrator = false;
            String firstEnabledGoogleModelId = null;
            Iterator<String> existingKeys = modelsObj.keys();
            while (existingKeys.hasNext()) {
                String k = existingKeys.next();
                if (k == null) continue;
                JSONObject entry = modelsObj.optJSONObject(k);
                boolean entryDisabled = entry != null && entry.optBoolean("disabled", false);
                if (isOrchestratorModelKey(k)) {
                    if (!entryDisabled && (sortedIds.isEmpty() || sortedIds.contains(k))) {
                        hadNativeOrchestrator = true;
                        if (!isCatalogQuotaExhausted(entry, nowMs)) {
                            hasEnabledOrchestrator = true;
                        }
                    }
                    continue;
                }
                if (!k.startsWith(AiProfileStore.BYOK_MODEL_PREFIX) && !entryDisabled
                        && !isCatalogQuotaExhausted(entry, nowMs)) {
                    if (firstEnabledGoogleModelId == null) {
                        firstEnabledGoogleModelId = k;
                    } else {
                        String kLow = k.toLowerCase(Locale.US);
                        String curLow = firstEnabledGoogleModelId.toLowerCase(Locale.US);
                        boolean curGood = curLow.contains("high") || curLow.contains("medium");
                        boolean kGood = kLow.contains("high") || kLow.contains("medium");
                        if (!curGood && kGood) {
                            firstEnabledGoogleModelId = k;
                        }
                    }
                }
            }
            orchState.hasNativeEnabledOrchestrator = hasEnabledOrchestrator;

            boolean multiMode = cfg.optBoolean("multiProviderMode", false)
                    || "multi".equals(cfg.optString("activeProvider", ""));
            boolean autoFailover = cfg.optBoolean("autoFailover", true);
            AiProfileHealth health = AiProfileHealth.getInstance();

            List<AiProfileStore.ProfileSpec> profiles = AiModelManager.getUsableProfilesForHybrid(app);
            if (profiles.isEmpty()) {
                return;
            }

            java.util.Set<String> healthyModelIds = new java.util.HashSet<>();
            if (multiMode) {
                for (AiProfileStore.ProfileSpec sp : profiles) {
                    if (sp == null || health.isHardBlocked(sp.id, nowMs)) continue;
                    for (String mid : sp.enabledModelIds) {
                        if (mid != null && !mid.isEmpty()) {
                            healthyModelIds.add(mid.toLowerCase(Locale.US));
                        }
                    }
                }
            }

            class PendingByokEntry {
                final String modelKey;
                final String disp;
                final boolean supportsThinking;
                final boolean supportsImages;
                final long maxTokens;
                final long maxOutputTokens;
                final String tagTitle;
                final boolean disabled;

                PendingByokEntry(String modelKey, String disp, boolean supportsThinking,
                                 boolean supportsImages, long maxTokens, long maxOutputTokens,
                                 String tagTitle, boolean disabled) {
                    this.modelKey = modelKey;
                    this.disp = disp;
                    this.supportsThinking = supportsThinking;
                    this.supportsImages = supportsImages;
                    this.maxTokens = maxTokens;
                    this.maxOutputTokens = maxOutputTokens;
                    this.tagTitle = tagTitle;
                    this.disabled = disabled;
                }
            }

            List<PendingByokEntry> pending = new ArrayList<>();
            java.util.Set<String> activeKeys = new java.util.LinkedHashSet<>();
            int maxByokSlots = AiProfileStore.BYOK_PLACEHOLDER_MAX - AiProfileStore.BYOK_PLACEHOLDER_START;

            int limitCount = !multiMode ? 1 : profiles.size();
            for (int pi = 0; pi < limitCount; pi++) {
                AiProfileStore.ProfileSpec spec = profiles.get(pi);
                if (spec == null || spec.rawJson == null) continue;
                AiModelManager.ensureCapabilitiesSynced(app, spec);

                boolean isLocalProfile = isLocalProfile(spec);
                boolean blocked = health.isHardBlocked(spec.id, nowMs);
                String statusCat = blocked ? health.getState(spec.id).status : "";
                String tag = blocked
                        ? (AiProfileHealth.STATUS_AUTH_ERROR.equals(statusCat) ? "Auth Err" : "Exhausted")
                        : (isLocalProfile ? "Local" : "API Key");
                String targetPid = !multiMode ? AiProfileStore.AUTO_PROFILE_ID : spec.id;
                boolean appendProfTag = multiMode && profiles.size() > 1;

                JSONArray mArr = spec.rawJson.optJSONArray("models");
                if (mArr == null) continue;
                for (int i = 0; i < mArr.length(); i++) {
                    if (pending.size() >= maxByokSlots) break;
                    JSONObject m = mArr.optJSONObject(i);
                    if (m == null || !m.optBoolean("enabled", true)) continue;
                    String rawId = m.optString("modelId", "").trim();
                    if (rawId.isEmpty()) continue;
                    if (multiMode && blocked && autoFailover && healthyModelIds.contains(rawId.toLowerCase(Locale.US))) {
                        continue;
                    }
                    String baseDisp = m.optString("displayName", rawId).trim();
                    if (appendProfTag && !baseDisp.contains(spec.name)) {
                        baseDisp = baseDisp + " [" + spec.name + "]";
                    }
                    boolean supportsThinking = m.optBoolean("supportsThinking", false);
                    boolean supportsImages = m.optBoolean("supportsImages", !isLocalProfile);
                    long realMaxTokens = m.optLong("maxTokens", isLocalProfile ? 8192L : 128000L);
                    boolean compactLocal = shouldCompactLocalPrompt(spec);
                    long maxTokens = resolveCatalogMaxTokens(realMaxTokens, isLocalProfile, compactLocal);
                    long defaultMaxOut = isLocalProfile ? Math.min(4096L, Math.max(512L, realMaxTokens / 2L)) : 16384L;
                    long maxOut = m.optLong("maxOutputTokens", defaultMaxOut);

                    List<String> efforts = extractCanonicalEfforts(m);
                    int remainingSlots = maxByokSlots - pending.size();
                    if (efforts.size() >= 2 && efforts.size() <= remainingSlots) {
                        for (String ef : efforts) {
                            String efKey = AiProfileStore.makeByokModelKey(targetPid, rawId, ef);
                            String efDisp = baseDisp + " (" + AiProfileStore.formatEffortDisplayName(ef) + ")";
                            boolean efThink = !"none".equals(ef);
                            if (activeKeys.add(efKey)) {
                                pending.add(new PendingByokEntry(
                                        efKey, efDisp, efThink, supportsImages, maxTokens, maxOut, tag, blocked));
                            }
                        }
                    } else {
                        String modelKey = AiProfileStore.makeByokModelKey(targetPid, rawId);
                        if (activeKeys.add(modelKey)) {
                            pending.add(new PendingByokEntry(
                                    modelKey, baseDisp, supportsThinking, supportsImages, maxTokens, maxOut, tag, blocked));
                        }
                    }
                }
            }

            List<String> injectedIds = new ArrayList<>();
            for (PendingByokEntry entry : pending) {
                if (injectedIds.size() >= maxByokSlots) break;
                int slot = AiModelManager.allocateStableByokSlot(app, entry.modelKey, activeKeys);
                String enumName = "MODEL_PLACEHOLDER_M" + slot;
                JSONObject info = buildCatalogModelEntry(
                        entry.disp,
                        enumName,
                        entry.supportsThinking,
                        entry.supportsImages,
                        entry.maxTokens,
                        entry.maxOutputTokens,
                        entry.tagTitle,
                        entry.disabled
                );
                modelsObj.put(entry.modelKey, info);
                injectedIds.add(entry.modelKey);
            }

            if (injectedIds.isEmpty()) {
                orchState.syntheticOrchestratorFallbackModel = null;
                return;
            }

            // Inject a synthetic Orchestrator entry when Google didn't expose an enabled one so
            // accounts without a native Orchestrator can still pair Google Account <-> Custom API Key.
            if (!hasEnabledOrchestrator) {
                String firstByokKey = injectedIds.get(0);
                String orchKey = "gemini-pro-orchestrator-hybrid";
                String orchEnum = "MODEL_PLACEHOLDER_M" + AiProfileStore.BYOK_ORCHESTRATOR_SLOT;
                JSONObject orchInfo = buildCatalogModelEntry(
                        "Orchestrator",
                        orchEnum,
                        true,
                        1048576L,
                        32768L,
                        "Hybrid",
                        false
                );
                modelsObj.put(orchKey, orchInfo);
                injectedIds.add(0, orchKey);
                orchState.syntheticOrchestratorFallbackModel = hadNativeOrchestrator
                        ? firstByokKey
                        : ((firstEnabledGoogleModelId != null && !firstEnabledGoogleModelId.isEmpty())
                                ? firstEnabledGoogleModelId
                                : firstByokKey);
            } else {
                orchState.syntheticOrchestratorFallbackModel = null;
            }

            // Append injected model IDs into agentModelSorts[0].groups[0].modelIds so UI renders them
            JSONArray sorts = root.optJSONArray("agentModelSorts");
            if (sorts == null) {
                sorts = new JSONArray();
                root.put("agentModelSorts", sorts);
            }
            JSONObject firstSort = sorts.optJSONObject(0);
            if (firstSort == null) {
                firstSort = new JSONObject();
                firstSort.put("displayName", "Recommended");
                firstSort.put("groups", new JSONArray());
                sorts.put(firstSort);
            }
            JSONArray groups = firstSort.optJSONArray("groups");
            if (groups == null) {
                groups = new JSONArray();
                firstSort.put("groups", groups);
            }
            JSONObject targetGroup = groups.optJSONObject(0);
            if (targetGroup == null) {
                targetGroup = new JSONObject();
                targetGroup.put("modelIds", new JSONArray());
                groups.put(targetGroup);
            }
            JSONArray modelIds = targetGroup.optJSONArray("modelIds");
            if (modelIds == null) {
                modelIds = new JSONArray();
                targetGroup.put("modelIds", modelIds);
            }
            for (String id : injectedIds) {
                modelIds.put(id);
            }
        } catch (Exception e) {
            Log.w(TAG, "injectHybridModelsIntoCatalog error: " + e.getMessage());
        }
    }

    static final long COMPACT_LOCAL_CATALOG_MAX_TOKENS_FLOOR = 131072L;

    static long resolveCatalogMaxTokens(long modelMaxTokens, boolean isLocalProfile, boolean compactLocalPrompt) {
        long effective = modelMaxTokens > 0L ? modelMaxTokens : (isLocalProfile ? 8192L : 128000L);
        if (isLocalProfile && compactLocalPrompt && effective < COMPACT_LOCAL_CATALOG_MAX_TOKENS_FLOOR) {
            return COMPACT_LOCAL_CATALOG_MAX_TOKENS_FLOOR;
        }
        return effective;
    }

    private static JSONObject buildCatalogModelEntry(String displayName,
                                                     String modelEnumName,
                                                     boolean supportsThinking,
                                                     long maxTokens,
                                                     long maxOutputTokens,
                                                     String tagTitle,
                                                     boolean disabled) throws Exception {
        return buildCatalogModelEntry(
                displayName, modelEnumName, supportsThinking, true,
                maxTokens, maxOutputTokens, tagTitle, disabled);
    }

    static JSONObject buildCatalogModelEntry(String displayName,
                                             String modelEnumName,
                                             boolean supportsThinking,
                                             boolean supportsImages,
                                             long maxTokens,
                                             long maxOutputTokens,
                                             String tagTitle,
                                             boolean disabled) throws Exception {
        long effectiveMaxTokens = maxTokens > 0 ? maxTokens : 128000L;
        long rawMaxOut = maxOutputTokens > 0 ? maxOutputTokens : 16384L;
        // language_server requires maxOutputTokens <= 40000 (MaxTokenLimit = ctx - 40000 must fit), so hard-cap at 32768.
        long effectiveMaxOut = Math.min(Math.min(rawMaxOut, effectiveMaxTokens), 32768L);
        JSONObject info = new JSONObject();
        info.put("displayName", displayName);
        info.put("model", modelEnumName);
        // liblanguage_server utils.GetCheckpointConfig clamps GOOGLE_VERTEX/GOOGLE_GEMINI/ANTHROPIC_VERTEX
        // to 256000 tokens. EVERGREEN falls through to GetDefaultCheckpointConfigForModel (maxTokens - 40000)
        // while still being treated as a Gemini target by IsGeminiTarget/resolveAPIProvider.
        info.put("apiProvider", "API_PROVIDER_GOOGLE_EVERGREEN");
        info.put("modelProvider", "MODEL_PROVIDER_GOOGLE");
        info.put("supportsThinking", supportsThinking);
        info.put("supportsImages", supportsImages);
        info.put("recommended", true);
        if (disabled) {
            info.put("disabled", true);
        }
        info.put("maxTokens", effectiveMaxTokens);
        info.put("maxOutputTokens", effectiveMaxOut);
        if (supportsThinking) {
            info.put("thinkingBudget", Math.min(16384L, Math.max(1024L, effectiveMaxTokens / 4L)));
        }
        if (tagTitle != null && !tagTitle.isEmpty()) {
            info.put("tagTitle", tagTitle);
        }
        JSONObject quota = new JSONObject();
        quota.put("remainingFraction", disabled ? 0.0 : 1.0);
        info.put("quotaInfo", quota);

        JSONObject mime = new JSONObject();
        mime.put("text/plain", true);
        if (supportsImages) {
            mime.put("image/png", true);
            mime.put("image/jpeg", true);
            mime.put("image/webp", true);
            mime.put("application/pdf", true);
        }
        info.put("supportedMimeTypes", mime);
        return info;
    }

    static String normalizeByokModelKey(String model) {
        if (model == null) {
            return "";
        }
        String m = model.trim();
        int idx = m.indexOf(AiProfileStore.BYOK_MODEL_PREFIX);
        if (idx == 0 || (idx > 0 && m.charAt(idx - 1) == '/')) {
            return m.substring(idx);
        }
        return m;
    }

    static String resolveEffectiveOrchestratorModel(String model, boolean strictOAuthPassthrough) {
        if (model == null) {
            return "";
        }
        OrchestratorRoutingState orchState = orchestratorStateFor(strictOAuthPassthrough);
        if ("gemini-pro-orchestrator-hybrid".equals(model)
                || (!orchState.hasNativeEnabledOrchestrator && "gemini-pro-orchestrator".equals(model))) {
            String fallback = orchState.syntheticOrchestratorFallbackModel;
            if (fallback != null && !fallback.isEmpty()) {
                return fallback;
            }
        }
        return model;
    }

    private static String resolveFallbackByokKeyFromConfig(Context app) {
        if (app == null) {
            return null;
        }
        try {
            List<AiProfileStore.ProfileSpec> profiles = AiModelManager.getUsableProfilesForHybrid(app);
            boolean multiMode = AiModelManager.isMultiProviderMode(app);
            for (AiProfileStore.ProfileSpec spec : profiles) {
                if (spec == null || spec.enabledModelIds.isEmpty()) {
                    continue;
                }
                String targetPid = !multiMode ? AiProfileStore.AUTO_PROFILE_ID : spec.id;
                return AiProfileStore.makeByokModelKey(targetPid, spec.enabledModelIds.get(0));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Maps a catalog placeholder enum ({@code MODEL_PLACEHOLDER_M15xx}, as sent by
     * {@code language_server} for injected BYOK models) back to its {@code agy-byok::} key.
     * Returns {@code null} for real Google models and for unknown slots.
     */
    static String resolvePlaceholderByokModelKey(Context app, String model) {
        if (app == null) {
            return null;
        }
        int slot = parsePlaceholderSlot(model);
        if (slot < 0) {
            return null;
        }
        return AiModelManager.resolveByokModelKeyForSlot(app, slot);
    }

    /**
     * Extracts the numeric slot from a catalog placeholder enum ({@code MODEL_PLACEHOLDER_M15xx}).
     * Returns {@code -1} for real Google model ids and out-of-range slots.
     */
    static int parsePlaceholderSlot(String model) {
        if (model == null) {
            return -1;
        }
        String m = model.trim();
        int slash = m.lastIndexOf('/');
        if (slash >= 0) {
            m = m.substring(slash + 1);
        }
        m = m.toUpperCase(java.util.Locale.US);
        if (!m.startsWith("MODEL_PLACEHOLDER_M")) {
            return -1;
        }
        int slot;
        try {
            slot = Integer.parseInt(m.substring("MODEL_PLACEHOLDER_M".length()).trim());
        } catch (Exception e) {
            return -1;
        }
        if (slot < AiProfileStore.BYOK_PLACEHOLDER_START && slot != AiProfileStore.BYOK_ORCHESTRATOR_SLOT) {
            return -1;
        }
        return slot;
    }

    static void setOrchestratorStateForTest(boolean strictOAuthPassthrough,
                                            boolean hasNativeEnabled,
                                            String fallbackModel) {
        OrchestratorRoutingState orchState = orchestratorStateFor(strictOAuthPassthrough);
        orchState.hasNativeEnabledOrchestrator = hasNativeEnabled;
        orchState.syntheticOrchestratorFallbackModel = fallbackModel;
    }

    static OrchestratorRoutingState getOrchestratorStateForTest(boolean strictOAuthPassthrough) {
        return orchestratorStateFor(strictOAuthPassthrough);
    }

    private static void handleModelInference(Context app,
                                             String method,
                                             String subPath,
                                             Map<String, String> headers,
                                             String bodyStr,
                                             CommitTrackingOutputStream clientOut,
                                             AtomicReference<HttpURLConnection> activeUpstream,
                                             AtomicBoolean clientCancelled,
                                             StreamMetrics streamMetrics,
                                             boolean strictOAuthPassthrough) throws Exception {
        JSONObject reqJson = bodyStr.isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
        String originalModel = reqJson.optString("model", "").trim();
        String model = resolveEffectiveOrchestratorModel(
                normalizeByokModelKey(originalModel), strictOAuthPassthrough);
        int placeholderSlot = parsePlaceholderSlot(model);
        if (placeholderSlot == AiProfileStore.BYOK_ORCHESTRATOR_SLOT) {
            model = resolveEffectiveOrchestratorModel("gemini-pro-orchestrator-hybrid", strictOAuthPassthrough);
        } else if (placeholderSlot >= 0) {
            String placeholderKey = resolvePlaceholderByokModelKey(app, model);
            if (placeholderKey == null) {
                // A BYOK placeholder slot with no live mapping would be forwarded to Google as an
                // unknown model and come back as 404 NOT_FOUND; fail with an actionable error instead.
                writeHttpJsonError(clientOut, 400,
                        "Unknown BYOK model slot " + model + ". Re-select the model in the Model Picker.");
                return;
            }
            model = placeholderKey;
        }
        model = normalizeByokModelKey(model);
        if ("gemini-pro-orchestrator-hybrid".equals(model)) {
            String fallbackByok = resolveFallbackByokKeyFromConfig(app);
            if (fallbackByok != null && !fallbackByok.isEmpty()) {
                model = fallbackByok;
            } else {
                writeHttpJsonError(clientOut, 400,
                        "Hybrid Orchestrator has no active fallback model. Refresh models or re-select a model in the Model Picker.");
                return;
            }
        }
        if (!model.equals(originalModel) && !model.startsWith(AiProfileStore.BYOK_MODEL_PREFIX)) {
            reqJson.put("model", model);
            bodyStr = reqJson.toString();
        }

        if (model.startsWith(AiProfileStore.BYOK_MODEL_PREFIX)) {
            if (subPath.startsWith("/v1internal:countTokens")) {
                int approxTokens = estimateByokCountTokens(app, model, reqJson);
                JSONObject ct = new JSONObject();
                ct.put("totalTokens", approxTokens);
                writeRawResponse(clientOut, 200, "application/json; charset=utf-8",
                        ct.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }
            boolean isStream = subPath.contains("streamGenerateContent");
            proxyByokInference(app, model, reqJson, isStream, clientOut, activeUpstream, clientCancelled, streamMetrics);
            return;
        }

        forwardToGoogleUpstream(app, method, subPath, headers, bodyStr, true, clientOut,
                activeUpstream, clientCancelled, streamMetrics, strictOAuthPassthrough);
    }

    private static void proxyByokInference(Context app,
                                           String byokModelKey,
                                           JSONObject cloudCodeReq,
                                           boolean isStream,
                                           CommitTrackingOutputStream clientOut,
                                           AtomicReference<HttpURLConnection> activeUpstream,
                                           AtomicBoolean clientCancelled,
                                           StreamMetrics streamMetrics) throws Exception {
        AiModelManager.ensureHealthLoaded(app);
        String[] parsed = AiProfileStore.parseByokModelKey(byokModelKey);
        if (parsed == null) {
            writeHttpJsonError(clientOut, 400, "Invalid BYOK model key: " + byokModelKey);
            return;
        }
        String preferredProfileId = parsed[0];
        String baseModelId = parsed[1];

        JSONObject cfg = AiModelManager.getConfig(app);
        List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
        String activeProfileId = cfg.optString("activeProfileId", "");
        boolean autoFailover = cfg.optBoolean("autoFailover", true);
        long cooldownMs = Math.max(30L, cfg.optLong("failoverCooldownSeconds",
                AiProfileStore.DEFAULT_COOLDOWN_SECONDS)) * 1000L;

        AiProfileHealth health = AiProfileHealth.getInstance();
        long nowMs = System.currentTimeMillis();
        List<AiProfileStore.ProfileSpec> usable = AiModelManager.filterUsableSpecs(allSpecs);
        List<AiProfileStore.ProfileSpec> chain = selectByokCandidateChain(
                allSpecs, activeProfileId, preferredProfileId, autoFailover, health, nowMs);
        boolean explicitLocalHf = LOCAL_HF_PROFILE_ID.equals(preferredProfileId);

        if (chain.isEmpty()) {
            int errStatus = usable.isEmpty() ? 400 : 429;
            writeHttpJsonError(clientOut, errStatus,
                    AiModelManager.buildExhaustedPoolErrorMessage(usable, health, nowMs));
            return;
        }

        JSONObject innerGeminiReq = cloudCodeReq.optJSONObject("request");
        if (innerGeminiReq == null) {
            innerGeminiReq = cloudCodeReq;
        }

        AiProfileStore.ProfileSpec primary = chain.get(0);
        AiProfileStore.ProfileSpec configuredActive = findSpecById(allSpecs, activeProfileId);
        String requestedEffort = AiProfileStore.parseByokModelEffort(byokModelKey);
        boolean requestedIsReasoning = (!requestedEffort.isEmpty() && !"none".equals(requestedEffort))
                || AiProfileStore.isReasoningModelId(baseModelId);
        StringBuilder failureSummary = new StringBuilder();
        String lastReason = "";
        int lastStatus = 502;
        boolean hardBlockedAny = false;

        for (int i = 0; i < chain.size(); i++) {
            AiProfileStore.ProfileSpec cand = chain.get(i);
            String actualModelId = AiProfileStore.resolveModelForProfile(
                    cand, baseModelId, primary.providerId, requestedIsReasoning);
            List<String> candEfforts = findModelSupportedEfforts(cand, actualModelId);
            String effectiveEffort = AiProfileStore.clampEffortForSupported(requestedEffort, candEfforts);

            ByokAttemptResult res = executeByokAttempt(
                    app, cand, actualModelId, effectiveEffort, innerGeminiReq, isStream, cooldownMs,
                    clientOut, activeUpstream, clientCancelled, streamMetrics);
            if (res.outcome == AttemptOutcome.SUCCEEDED) {
                health.recordSuccess(cand.id, System.currentTimeMillis());
                if (!explicitLocalHf && (i > 0 || !cand.id.equals(activeProfileId))) {
                    AiProfileStore.ProfileSpec fromSpec = i > 0 ? primary : configuredActive;
                    String reason = !lastReason.isEmpty()
                            ? lastReason
                            : "Previous active profile exhausted/blocked";
                    AiModelManager.promoteActiveProfileOnFailover(app, fromSpec, cand, reason, actualModelId);
                }
                if (hardBlockedAny) {
                    scheduleDebouncedCatalogInvalidation(app);
                }
                return;
            }
            if (res.outcome == AttemptOutcome.COMMITTED_ERROR) {
                // Response headers already hit the wire (or client cancelled); never fail over
                // to a second profile or append a second HTTP response to the open stream.
                return;
            }
            if (res.outcome == AttemptOutcome.TERMINAL_ERROR) {
                if (!clientOut.isCommitted()) {
                    writeRawResponse(clientOut, res.httpStatus, res.contentType,
                            res.errorBody.getBytes(StandardCharsets.UTF_8));
                }
                return;
            }
            if (res.decision != null) {
                health.recordFailure(cand.id, res.decision, System.currentTimeMillis());
                lastReason = res.decision.shortReason;
                if (AiProfileHealth.STATUS_EXHAUSTED.equals(res.decision.category)
                        || AiProfileHealth.STATUS_AUTH_ERROR.equals(res.decision.category)) {
                    hardBlockedAny = true;
                }
            } else {
                lastReason = "HTTP " + res.httpStatus;
            }
            if (res.httpStatus > 0) lastStatus = res.httpStatus;
            if (failureSummary.length() > 0) failureSummary.append("; ");
            failureSummary.append(cand.name).append(": ").append(lastReason);
        }

        if (hardBlockedAny) {
            scheduleDebouncedCatalogInvalidation(app);
        }
        if (!clientOut.isCommitted()) {
            writeHttpJsonError(clientOut, lastStatus,
                    "All " + chain.size() + " BYOK profile(s) failed: " + failureSummary);
        }
    }

    /**
     * Estimates tokens for {@code /v1internal:countTokens} on BYOK requests, always stripping
     * base64 image payloads and applying compacted-local scaling for compacted local models so
     * the context meter never falsely spikes to 100%.
     */
    static int estimateByokCountTokens(Context app, String byokModelKey, JSONObject reqJson) {
        if (reqJson == null) return 1;
        String[] parsed = AiProfileStore.parseByokModelKey(byokModelKey);
        boolean isCompactedLocal = false;
        int localCtx = 8192;
        if (parsed != null) {
            String pid = parsed[0];
            String mid = parsed[1];
            if (LOCAL_HF_PROFILE_ID.equals(pid)) {
                isCompactedLocal = true;
                LocalModelLoader loader = localModelLoader;
                if (loader != null) {
                    try {
                        int live = loader.getEffectiveContextTokens(mid);
                        if (live > 0) localCtx = live;
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (app != null) {
                try {
                    JSONObject cfg = AiModelManager.getConfig(app);
                    AiProfileStore.ProfileSpec spec = findSpecById(AiProfileStore.extractSpecs(cfg), pid);
                    if (spec != null) {
                        isCompactedLocal = isLocalProfile(spec) && shouldCompactLocalPrompt(spec);
                        if (isCompactedLocal) {
                            JSONObject entry = findModelEntry(spec, mid);
                            if (entry != null && entry.optLong("maxTokens", 0L) > 0L) {
                                localCtx = (int) Math.min(Integer.MAX_VALUE, entry.optLong("maxTokens"));
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (isCompactedLocal) {
            return GeminiWireTranslator.estimateCompactedLocalGeminiTokens(reqJson, localCtx);
        }
        return GeminiWireTranslator.estimatePromptTokens(reqJson);
    }

    /**
     * Builds the failover candidate chain for BYOK inference, strictly isolating explicit
     * {@code local-huggingface} requests so they NEVER silently fail over to cloud API profiles.
     */
    static List<AiProfileStore.ProfileSpec> selectByokCandidateChain(
            List<AiProfileStore.ProfileSpec> allSpecs,
            String activeProfileId,
            String preferredProfileId,
            boolean autoFailover,
            AiProfileHealth health,
            long nowMs) {
        if (LOCAL_HF_PROFILE_ID.equals(preferredProfileId)) {
            AiProfileStore.ProfileSpec localSpec = findSpecById(allSpecs, LOCAL_HF_PROFILE_ID);
            if (localSpec != null && localSpec.enabled) {
                return java.util.Collections.singletonList(localSpec);
            }
            return java.util.Collections.emptyList();
        }
        return AiProfileStore.buildCandidateChain(
                allSpecs, activeProfileId, preferredProfileId, null, autoFailover, health, nowMs);
    }

    private static AiProfileStore.ProfileSpec findSpecById(List<AiProfileStore.ProfileSpec> list, String id) {
        if (list == null || id == null || id.isEmpty()) return null;
        for (AiProfileStore.ProfileSpec s : list) {
            if (s != null && id.equals(s.id)) return s;
        }
        return null;
    }

    private static void scheduleDebouncedCatalogInvalidation(final Context app) {
        long now = System.currentTimeMillis();
        if (now - lastCatalogInvalidationMs < 10_000L) {
            return;
        }
        lastCatalogInvalidationMs = now;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    invalidateCoreCaches(app);
                } catch (Throwable ignored) {
                }
            }
        }, "AgyByokCatalogRefresh");
        t.setDaemon(true);
        t.start();
    }

    enum AttemptOutcome {
        SUCCEEDED, FAILOVER_RETRYABLE, TERMINAL_ERROR, COMMITTED_ERROR
    }

    static final class ByokAttemptResult {
        final AttemptOutcome outcome;
        final AiProfileHealth.FailureDecision decision;
        final int httpStatus;
        final String contentType;
        final String errorBody;

        ByokAttemptResult(AttemptOutcome outcome, AiProfileHealth.FailureDecision decision,
                          int httpStatus, String contentType, String errorBody) {
            this.outcome = outcome;
            this.decision = decision;
            this.httpStatus = httpStatus;
            this.contentType = contentType;
            this.errorBody = errorBody;
        }
    }

    private static List<String> extractCanonicalEfforts(JSONObject modelJson) {
        if (modelJson == null || !modelJson.has("supportedEfforts")) {
            return java.util.Collections.emptyList();
        }
        JSONArray arr = modelJson.optJSONArray("supportedEfforts");
        if (arr == null || arr.length() == 0) {
            return java.util.Collections.emptyList();
        }
        List<String> raw = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim();
            if (!s.isEmpty()) raw.add(s);
        }
        return AiProfileStore.canonicalizeEfforts(raw);
    }

    private static List<String> findModelSupportedEfforts(AiProfileStore.ProfileSpec spec, String modelId) {
        if (spec == null || spec.rawJson == null || modelId == null || modelId.isEmpty()) {
            return null;
        }
        JSONArray mArr = spec.rawJson.optJSONArray("models");
        if (mArr == null) {
            return null;
        }
        for (int i = 0; i < mArr.length(); i++) {
            JSONObject m = mArr.optJSONObject(i);
            if (m != null && modelId.equalsIgnoreCase(m.optString("modelId", "").trim())) {
                if (!m.has("supportedEfforts")) {
                    return null;
                }
                return extractCanonicalEfforts(m);
            }
        }
        return null;
    }

    static String buildLoaderFailureErrorJson(String modelId) {
        String safeModelId = modelId != null ? modelId : "";
        try {
            return new JSONObject()
                    .put("error", "Local model loader failed to load " + safeModelId)
                    .toString();
        } catch (Exception e) {
            return "{\"error\":\"Local model loader failed to load model\"}";
        }
    }

    private static JSONObject findModelEntry(AiProfileStore.ProfileSpec spec, String modelId) {
        if (spec == null || spec.rawJson == null || modelId == null || modelId.isEmpty()) {
            return null;
        }
        JSONArray mArr = spec.rawJson.optJSONArray("models");
        if (mArr == null) {
            return null;
        }
        for (int i = 0; i < mArr.length(); i++) {
            JSONObject m = mArr.optJSONObject(i);
            if (m != null && modelId.equalsIgnoreCase(m.optString("modelId", "").trim())) {
                return m;
            }
        }
        return null;
    }

    static boolean resolveModelSupportsImages(AiProfileStore.ProfileSpec spec, String modelId) {
        boolean isLocal = isLocalProfile(spec);
        JSONObject m = findModelEntry(spec, modelId);
        if (m != null && m.has("supportsImages")) {
            return m.optBoolean("supportsImages", !isLocal);
        }
        return !isLocal;
    }

    static boolean resolveModelSupportsThinking(AiProfileStore.ProfileSpec spec,
                                                String modelId,
                                                String effectiveEffort) {
        if (effectiveEffort != null && !effectiveEffort.isEmpty() && !"none".equals(effectiveEffort)) {
            return true;
        }
        JSONObject m = findModelEntry(spec, modelId);
        if (m != null && m.has("supportsThinking")) {
            return m.optBoolean("supportsThinking", false);
        }
        return !isLocalProfile(spec);
    }

    static int resolveLiveLocalContextTokens(Context app,
                                             AiProfileStore.ProfileSpec cand,
                                             String actualModelId,
                                             LocalModelLoader loader) {
        if (loader != null) {
            try {
                int live = loader.getEffectiveContextTokens(actualModelId);
                if (live > 0) {
                    return live;
                }
            } catch (Throwable ignored) {
            }
        }
        if (app != null && cand != null && cand.id != null && !cand.id.isEmpty()) {
            try {
                JSONObject freshCfg = AiModelManager.getConfig(app);
                AiProfileStore.ProfileSpec freshSpec = findSpecById(
                        AiProfileStore.extractSpecs(freshCfg), cand.id);
                if (freshSpec != null) {
                    JSONObject freshEntry = findModelEntry(freshSpec, actualModelId);
                    if (freshEntry != null) {
                        long freshCtx = freshEntry.optLong("maxTokens", 0L);
                        if (freshCtx > 0L) {
                            return (int) Math.min(Integer.MAX_VALUE, freshCtx);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        JSONObject entry = findModelEntry(cand, actualModelId);
        long ctx = entry != null ? entry.optLong("maxTokens", 8192L) : 8192L;
        return (int) Math.min(Integer.MAX_VALUE, ctx > 0L ? ctx : 8192L);
    }

    static void clampLocalMaxTokens(JSONObject oaiReq, AiProfileStore.ProfileSpec spec, String modelId) {
        clampLocalMaxTokens(oaiReq, spec, modelId, 0);
    }

    static void clampLocalMaxTokens(JSONObject oaiReq,
                                    AiProfileStore.ProfileSpec spec,
                                    String modelId,
                                    int liveContextTokens) {
        if (oaiReq == null || !oaiReq.has("max_tokens") || spec == null) {
            return;
        }
        if (!isLocalProfile(spec)) {
            return;
        }
        int requested = oaiReq.optInt("max_tokens", 0);
        if (requested <= 0) {
            return;
        }
        JSONObject m = findModelEntry(spec, modelId);
        long ctx = liveContextTokens > 0
                ? (long) liveContextTokens
                : (m != null ? m.optLong("maxTokens", 8192L) : 8192L);
        if (ctx <= 0L) ctx = 8192L;
        long maxOut = m != null ? m.optLong("maxOutputTokens", 0L) : 0L;
        long cap = (maxOut > 0L) ? Math.min(maxOut, ctx) : ctx;
        if (cap > 0L && requested > cap) {
            try {
                oaiReq.put("max_tokens", (int) Math.min(Integer.MAX_VALUE, cap));
            } catch (Exception ignored) {
            }
        }
    }

    static ByokAttemptResult executeByokAttempt(Context app,
                                                AiProfileStore.ProfileSpec cand,
                                                String actualModelId,
                                                String effectiveEffort,
                                                JSONObject innerGeminiReq,
                                                boolean isStream,
                                                long cooldownMs,
                                                CommitTrackingOutputStream clientOut,
                                                AtomicReference<HttpURLConnection> activeUpstream,
                                                AtomicBoolean clientCancelled,
                                                StreamMetrics streamMetrics) {
        HttpURLConnection conn = null;
        boolean isManagedLocal = isManagedLocalProfile(cand);
        boolean isLocal = isLocalProfile(cand);
        boolean compactLocal = shouldCompactLocalPrompt(cand);
        LocalModelLoader activeLoader = isManagedLocal ? localModelLoader : null;
        boolean requestGuardActive = false;
        try {
            if (activeLoader != null) {
                activeLoader.beginRequest();
                requestGuardActive = true;
            }
            String proto = cand.wireProtocol;
            String targetUrl;
            JSONObject outboundReq;
            byte[] outBytes;
            int liveLocalCtx = 8192;

            if ("genai".equals(proto)) {
                String baseUrl = cand.baseUrl.isEmpty()
                        ? "https://generativelanguage.googleapis.com"
                        : cand.baseUrl;
                if (baseUrl.endsWith("/v1beta")) {
                    baseUrl = baseUrl.substring(0, baseUrl.length() - "/v1beta".length());
                }
                String action = isStream ? "streamGenerateContent?alt=sse" : "generateContent";
                targetUrl = baseUrl + "/v1beta/models/" + actualModelId + ":" + action;
                JSONObject genReq = innerGeminiReq;
                if (effectiveEffort != null && !effectiveEffort.isEmpty()) {
                    genReq = new JSONObject(innerGeminiReq.toString());
                    String cfgKey = genReq.has("generation_config") && !genReq.has("generationConfig")
                            ? "generation_config" : "generationConfig";
                    JSONObject genCfg = genReq.optJSONObject(cfgKey);
                    if (genCfg == null) {
                        genCfg = new JSONObject();
                        genReq.put(cfgKey, genCfg);
                    }
                    JSONObject thinkCfg = genCfg.optJSONObject("thinkingConfig");
                    if (thinkCfg == null) {
                        thinkCfg = new JSONObject();
                        genCfg.put("thinkingConfig", thinkCfg);
                    }
                    if ("none".equals(effectiveEffort)) {
                        thinkCfg.put("thinkingBudget", 0);
                    } else {
                        int budget = GeminiWireTranslator.mapEffortToAnthropicBudget(effectiveEffort, 65536);
                        if (budget > 0) {
                            thinkCfg.put("thinkingBudget", budget);
                        }
                    }
                }
                outboundReq = genReq;
                outBytes = genReq.toString().getBytes(StandardCharsets.UTF_8);
            } else if ("anthropic".equals(proto)) {
                String baseUrl = cand.baseUrl.isEmpty() ? "https://api.anthropic.com/v1" : cand.baseUrl;
                targetUrl = AiModelManager.resolveAnthropicMessagesUrl(baseUrl);
                JSONObject anthReq = GeminiWireTranslator.geminiToAnthropicRequest(
                        innerGeminiReq, actualModelId, cand.rawJson, isStream, effectiveEffort);
                outboundReq = anthReq;
                outBytes = anthReq.toString().getBytes(StandardCharsets.UTF_8);
            } else {
                if (activeLoader != null && !activeLoader.ensureLoaded(app, actualModelId, 90000)) {
                    String errBody = buildLoaderFailureErrorJson(actualModelId);
                    return new ByokAttemptResult(
                            AttemptOutcome.FAILOVER_RETRYABLE,
                            AiProfileHealth.classifyHttpFailure(503, errBody, null, cooldownMs),
                            503,
                            "application/json; charset=utf-8",
                            errBody);
                }
                targetUrl = AiModelManager.resolveOpenAiChatUrl(cand.baseUrl, cand.providerId, proto);
                JSONObject oaiReq = GeminiWireTranslator.geminiToOpenAiRequest(
                        innerGeminiReq, actualModelId, isStream, effectiveEffort, cand.providerId);
                GeminiWireTranslator.sanitizeOpenAiMessages(oaiReq);
                if (!resolveModelSupportsImages(cand, actualModelId)) {
                    GeminiWireTranslator.stripUnsupportedMediaForTextOnlyModel(oaiReq);
                }
                liveLocalCtx = isLocal
                        ? resolveLiveLocalContextTokens(app, cand, actualModelId, activeLoader)
                        : 8192;
                clampLocalMaxTokens(oaiReq, cand, actualModelId, isLocal ? liveLocalCtx : 0);
                if (compactLocal) {
                    GeminiWireTranslator.compactOpenAiRequestForLocal(
                            oaiReq,
                            resolveMaxLocalTools(cand),
                            liveLocalCtx);
                }
                outboundReq = oaiReq;
                outBytes = oaiReq.toString().getBytes(StandardCharsets.UTF_8);
            }

            boolean canAdaptiveLocalRetry = !"genai".equals(proto) && !"anthropic".equals(proto) && isLocal;
            int maxLocalAttempts = canAdaptiveLocalRetry ? 2 : 1;
            int currentLocalCtxBudget = liveLocalCtx;
            for (int localAttempt = 0; localAttempt < maxLocalAttempts; localAttempt++) {
                conn = (HttpURLConnection) new URL(targetUrl).openConnection();
                applyKeepAliveSslFactory(conn);
                if (activeUpstream != null) {
                    activeUpstream.set(conn);
                }
                if (clientCancelled != null && clientCancelled.get()) {
                    return new ByokAttemptResult(AttemptOutcome.COMMITTED_ERROR, null, 0, "", "");
                }
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(outBytes.length);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(isStream ? STREAM_READ_TIMEOUT_MS : GENERATE_READ_TIMEOUT_MS);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
                conn.setRequestProperty("Accept", isStream ? "text/event-stream" : "application/json");

                if ("genai".equals(proto)) {
                    if (!cand.apiKey.isEmpty()) {
                        conn.setRequestProperty("x-goog-api-key", cand.apiKey);
                    }
                } else if ("anthropic".equals(proto)) {
                    conn.setRequestProperty("anthropic-version", "2023-06-01");
                    if (!cand.apiKey.isEmpty()) {
                        conn.setRequestProperty("x-api-key", cand.apiKey);
                        if (!targetUrl.contains("api.anthropic.com")) {
                            conn.setRequestProperty("Authorization", "Bearer " + cand.apiKey);
                        }
                    }
                } else if (!cand.apiKey.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + cand.apiKey);
                    if ("openrouter".equals(cand.providerId)) {
                        conn.setRequestProperty("HTTP-Referer", "https://antigravity.google");
                        conn.setRequestProperty("X-Title", "Antigravity Android");
                    }
                }

                if (cand.rawJson != null) {
                    JSONObject ch = cand.rawJson.optJSONObject("customHeaders");
                    if (ch != null) {
                        Iterator<String> it = ch.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            String v = ch.optString(k, "").trim();
                            if (!k.trim().isEmpty() && !v.isEmpty()) {
                                conn.setRequestProperty(k.trim(), v);
                            }
                        }
                    }
                }

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(outBytes);
                    os.flush();
                }

                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    String errBody = readUtf8(conn.getErrorStream());
                    if (canAdaptiveLocalRetry && localAttempt == 0) {
                        ContextOverflowInfo overflow = parseContextOverflowError(status, errBody);
                        if (overflow != null) {
                            if (activeUpstream != null) {
                                activeUpstream.compareAndSet(conn, null);
                            }
                            conn.disconnect();
                            conn = null;
                            int retryCtx = computeTighterRetryContextBudget(overflow, currentLocalCtxBudget);
                            currentLocalCtxBudget = retryCtx;
                            logWarn("Local upstream HTTP 400 context overflow (n_ctx=" + overflow.nCtx
                                    + ", n_prompt=" + overflow.nPromptTokens
                                    + "); retrying once with tightened budget=" + retryCtx);
                            clampLocalMaxTokens(outboundReq, cand, actualModelId, retryCtx);
                            GeminiWireTranslator.compactOpenAiRequestForLocal(
                                    outboundReq,
                                    resolveMaxLocalTools(cand),
                                    retryCtx);
                            outBytes = outboundReq.toString().getBytes(StandardCharsets.UTF_8);
                            continue;
                        }
                    }
                    String retryAfter = conn.getHeaderField("Retry-After");
                    AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyHttpFailure(
                            status, errBody, retryAfter, cooldownMs);
                    if (decision.shouldFailover && !isManagedLocal) {
                        return new ByokAttemptResult(AttemptOutcome.FAILOVER_RETRYABLE, decision, status,
                                "application/json; charset=utf-8", errBody);
                    }
                    return new ByokAttemptResult(AttemptOutcome.TERMINAL_ERROR, null, status,
                            "application/json; charset=utf-8", errBody);
                }
                break;
            }

            int approxPromptTokens = GeminiWireTranslator.estimatePromptTokens(outboundReq);
            if ("genai".equals(proto)) {
                if (isStream) {
                    GeminiWireTranslator.wrapGenAiSseToCloudCode(conn.getInputStream(), clientOut, streamMetrics);
                } else {
                    String body = readUtf8(conn.getInputStream());
                    JSONObject wrap = new JSONObject();
                    wrap.put("response", new JSONObject(body.isEmpty() ? "{}" : body));
                    writeRawResponse(clientOut, 200, "application/json; charset=utf-8",
                            wrap.toString().getBytes(StandardCharsets.UTF_8));
                }
            } else if ("anthropic".equals(proto)) {
                if (isStream) {
                    GeminiWireTranslator.streamAnthropicSseToCloudCode(
                            conn.getInputStream(), clientOut, streamMetrics, approxPromptTokens);
                } else {
                    String body = readUtf8(conn.getInputStream());
                    JSONObject cc = GeminiWireTranslator.convertAnthropicJsonToCloudCode(
                            new JSONObject(body.isEmpty() ? "{}" : body), approxPromptTokens);
                    writeRawResponse(clientOut, 200, "application/json; charset=utf-8",
                            cc.toString().getBytes(StandardCharsets.UTF_8));
                }
            } else {
                boolean supportsThinking = resolveModelSupportsThinking(cand, actualModelId, effectiveEffort);
                if (isStream) {
                    GeminiWireTranslator.streamOpenAiSseToCloudCode(
                            conn.getInputStream(), clientOut, streamMetrics, approxPromptTokens, supportsThinking);
                } else {
                    String body = readUtf8(conn.getInputStream());
                    JSONObject cc = GeminiWireTranslator.convertOpenAiJsonToCloudCode(
                            new JSONObject(body.isEmpty() ? "{}" : body), approxPromptTokens, supportsThinking);
                    writeRawResponse(clientOut, 200, "application/json; charset=utf-8",
                            cc.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            return new ByokAttemptResult(AttemptOutcome.SUCCEEDED, null, 200, "", "");
        } catch (OutOfMemoryError | StackOverflowError err) {
            logWarn("BYOK attempt critical error (profile=" + cand.name + "): "
                    + err.getClass().getSimpleName() + ": " + err.getMessage());
            if (clientOut.isCommitted()) {
                return new ByokAttemptResult(AttemptOutcome.COMMITTED_ERROR, null, 0, "", "");
            }
            return new ByokAttemptResult(AttemptOutcome.TERMINAL_ERROR, null, 503,
                    "application/json; charset=utf-8",
                    "{\"error\":{\"message\":\"Proxy resource limit exceeded ("
                            + err.getClass().getSimpleName() + ")\",\"code\":503}}");
        } catch (Exception e) {
            String metricsSummary = streamMetrics != null
                    ? streamMetrics.formatSummary(actualModelId)
                    : ("subPath=" + actualModelId);
            if (clientCancelled != null && clientCancelled.get()) {
                logWarn("BYOK stream cancelled by client (profile=" + cand.name
                        + " " + metricsSummary + ")");
                return new ByokAttemptResult(AttemptOutcome.COMMITTED_ERROR, null, 0, "", "");
            }
            if (clientOut.isCommitted()) {
                logWarn("BYOK stream aborted after headers committed (profile=" + cand.name
                        + " " + metricsSummary + "): "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
                return new ByokAttemptResult(AttemptOutcome.COMMITTED_ERROR, null, 0, "", "");
            }
            AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyNetworkFailure(e, cooldownMs);
            return new ByokAttemptResult(AttemptOutcome.FAILOVER_RETRYABLE, decision, 502,
                    "application/json; charset=utf-8", "");
        } finally {
            if (activeUpstream != null) {
                activeUpstream.compareAndSet(conn, null);
            }
            if (conn != null) conn.disconnect();
            if (requestGuardActive) {
                try {
                    activeLoader.endRequest();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Google CloudCode Upstream Forwarding & Token/Project Injection
    // -------------------------------------------------------------------------

    static boolean shouldRejectMissingOverrideToken(boolean hasOverride, String overrideAccessToken) {
        return hasOverride && (overrideAccessToken == null || overrideAccessToken.trim().isEmpty());
    }

    private static final class UpstreamConnectionResult {
        final HttpURLConnection conn;
        final int status;
        final GoogleAccountPool.AccountEntry activeAccount;
        final String errorMessage;

        UpstreamConnectionResult(HttpURLConnection conn, int status,
                                 GoogleAccountPool.AccountEntry activeAccount, String errorMessage) {
            this.conn = conn;
            this.status = status;
            this.activeAccount = activeAccount;
            this.errorMessage = errorMessage;
        }
    }

    private static final class OpenedGoogleConn {
        final HttpURLConnection conn;
        final int status;

        OpenedGoogleConn(HttpURLConnection conn, int status) {
            this.conn = conn;
            this.status = status;
        }
    }

    private static OpenedGoogleConn openGoogleHostAndReadStatus(
            final String host,
            final String method,
            final String subPath,
            final Map<String, String> headers,
            final String bodyStr,
            final String accessToken,
            final boolean strictOAuthPassthrough,
            final AtomicReference<HttpURLConnection> activeUpstream,
            final AtomicBoolean clientCancelled) throws IOException {
        return openWithPreHeaderRetry(new UpstreamAttemptOpener<OpenedGoogleConn>() {
            @Override
            public OpenedGoogleConn open(boolean forceFreshConnection) throws IOException {
                HttpURLConnection c = openGoogleConnectionToHost(
                        host, method, subPath, headers, bodyStr, accessToken,
                        strictOAuthPassthrough, forceFreshConnection, activeUpstream, clientCancelled);
                try {
                    int code = c.getResponseCode();
                    return new OpenedGoogleConn(c, code);
                } catch (IOException e) {
                    if (activeUpstream != null) {
                        activeUpstream.compareAndSet(c, null);
                    }
                    c.disconnect();
                    throw e;
                }
            }
        }, clientCancelled);
    }

    private static UpstreamConnectionResult openGoogleUpstream(Context app,
                                                             String method,
                                                             String subPath,
                                                             Map<String, String> headers,
                                                             String bodyStr,
                                                             AtomicReference<HttpURLConnection> activeUpstream,
                                                             AtomicBoolean clientCancelled,
                                                             boolean strictOAuthPassthrough) throws IOException {
        String overrideId = strictOAuthPassthrough ? null : switchedAccountOverrideId;
        boolean hasOverride = shouldApplySwitchedAccountOverride(strictOAuthPassthrough, overrideId);
        GoogleAccountPool.AccountEntry active = hasOverride ? GoogleAccountManager.getActiveAccountCopy(app) : null;
        String token = (hasOverride && active != null) ? resolveAccessToken(app, active, false) : "";
        if (!strictOAuthPassthrough && shouldRejectMissingOverrideToken(hasOverride, token)) {
            logWarn("Refusing upstream call without active override token (account="
                    + (active != null ? active.id : overrideId) + ") for " + subPath);
            return new UpstreamConnectionResult(null, 401, active,
                    "Active Google account OAuth token unavailable; please sign in again");
        }

        String projectId = (hasOverride && active != null) ? getCachedProjectId(active.id) : "";
        if (hasOverride && active != null && projectId.isEmpty() && !subPath.contains("loadCodeAssist")) {
            projectId = resolveProjectId(app, active.id, token);
        }
        String preparedBody = maybeRewriteProjectInJson(bodyStr, projectId, subPath, strictOAuthPassthrough);

        OpenedGoogleConn opened = openGoogleHostAndReadStatus(
                CLOUDCODE_HOSTS[0], method, subPath, headers, preparedBody, token,
                strictOAuthPassthrough, activeUpstream, clientCancelled);
        HttpURLConnection conn = opened.conn;
        int status = opened.status;
        if (status == 401 && hasOverride && active != null) {
            if (activeUpstream != null) activeUpstream.compareAndSet(conn, null);
            conn.disconnect();
            token = resolveAccessToken(app, active, true);
            if (shouldRejectMissingOverrideToken(true, token)) {
                return new UpstreamConnectionResult(null, 401, active,
                        "Active Google account OAuth token expired; please sign in again");
            }
            if (projectId.isEmpty() && !subPath.contains("loadCodeAssist")) {
                projectId = resolveProjectId(app, active.id, token);
                preparedBody = maybeRewriteProjectInJson(bodyStr, projectId, subPath, false);
            }
            opened = openGoogleHostAndReadStatus(
                    CLOUDCODE_HOSTS[0], method, subPath, headers, preparedBody, token,
                    strictOAuthPassthrough, activeUpstream, clientCancelled);
            conn = opened.conn;
            status = opened.status;
        }
        if ((status == 404 || status >= 500) && CLOUDCODE_HOSTS.length > 1
                && (clientCancelled == null || !clientCancelled.get())) {
            if (activeUpstream != null) activeUpstream.compareAndSet(conn, null);
            conn.disconnect();
            opened = openGoogleHostAndReadStatus(
                    CLOUDCODE_HOSTS[1], method, subPath, headers, preparedBody, token,
                    strictOAuthPassthrough, activeUpstream, clientCancelled);
            conn = opened.conn;
            status = opened.status;
        }
        return new UpstreamConnectionResult(conn, status, strictOAuthPassthrough ? null : active, "");
    }

    static void writeHttpChunk(OutputStream out, byte[] data, int off, int len) throws IOException {
        if (data == null || len <= 0) {
            return;
        }
        out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(data, off, len);
        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    static void writeHttpChunk(OutputStream out, byte[] data) throws IOException {
        if (data != null && data.length > 0) {
            writeHttpChunk(out, data, 0, data.length);
        }
    }

    static void writeHttpChunkTerminator(OutputStream out) throws IOException {
        out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    static void writeChunkedStreamResponse(int status,
                                           String contentType,
                                           String contentEncoding,
                                           InputStream upstreamIn,
                                           OutputStream clientOut) throws IOException {
        writeChunkedStreamResponse(status, contentType, contentEncoding, upstreamIn, clientOut, null);
    }

    static void writeChunkedStreamResponse(int status,
                                           String contentType,
                                           String contentEncoding,
                                           InputStream upstreamIn,
                                           OutputStream clientOut,
                                           StreamMetrics metrics) throws IOException {
        String ct = (contentType == null || contentType.isEmpty())
                ? "application/json; charset=utf-8" : contentType;
        String hdr = "HTTP/1.1 " + status + " " + (status < 400 ? "OK" : "Error") + "\r\n"
                + "Content-Type: " + ct + "\r\n"
                + (contentEncoding != null && !contentEncoding.isEmpty()
                        ? ("Content-Encoding: " + contentEncoding + "\r\n") : "")
                + "Transfer-Encoding: chunked\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        clientOut.write(hdr.getBytes(StandardCharsets.UTF_8));
        clientOut.flush();
        if (metrics != null) {
            metrics.markActivity();
        }
        if (upstreamIn != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = upstreamIn.read(buf)) != -1) {
                if (n == 0) continue;
                writeHttpChunk(clientOut, buf, 0, n);
                if (metrics != null) {
                    metrics.recordChunk(n);
                }
            }
        }
        // Emit terminating chunk strictly on clean EOF so mid-stream upstream aborts
        // surface as io.ErrUnexpectedEOF rather than truncated-but-200-complete SSE.
        writeHttpChunkTerminator(clientOut);
    }

    private static void forwardToGoogleUpstream(Context app,
                                                String method,
                                                String subPath,
                                                Map<String, String> headers,
                                                String bodyStr,
                                                boolean allowStream,
                                                OutputStream clientOut,
                                                AtomicReference<HttpURLConnection> activeUpstream,
                                                AtomicBoolean clientCancelled,
                                                StreamMetrics streamMetrics,
                                                boolean strictOAuthPassthrough) throws Exception {
        UpstreamConnectionResult up = openGoogleUpstream(
                app, method, subPath, headers, bodyStr, activeUpstream, clientCancelled, strictOAuthPassthrough);
        if (up.conn == null) {
            writeHttpJsonError(clientOut, up.status, up.errorMessage);
            return;
        }
        HttpURLConnection conn = up.conn;
        int status = up.status;
        GoogleAccountPool.AccountEntry active = up.activeAccount;

        try {
            String ct = conn.getContentType();
            if (ct == null || ct.isEmpty()) ct = "application/json; charset=utf-8";
            String ce = conn.getContentEncoding();

            InputStream in = (status >= 200 && status < 400) ? conn.getInputStream() : conn.getErrorStream();
            boolean isLoadCodeAssist = subPath.contains("loadCodeAssist") && status >= 200 && status < 300;
            boolean bodyless = "HEAD".equalsIgnoreCase(method) || status == 204 || status == 304;
            boolean isStream = allowStream && !bodyless && (ct.toLowerCase(Locale.US).contains("text/event-stream")
                    || subPath.contains("streamGenerateContent")
                    || subPath.contains("streamProxyCommand"));

            if (isStream && !isLoadCodeAssist) {
                writeChunkedStreamResponse(status, ct, ce, in, clientOut, streamMetrics);
                return;
            }

            byte[] respBytes = readAllBytes(in);
            if (shouldCacheLoadCodeAssistProject(strictOAuthPassthrough, isLoadCodeAssist, active != null)) {
                try {
                    byte[] plain = isGzipped(ce) ? gunzip(respBytes) : respBytes;
                    JSONObject lca = new JSONObject(new String(plain, StandardCharsets.UTF_8));
                    String proj = extractProjectIdFromLoadCodeAssist(lca);
                    if (!proj.isEmpty()) {
                        CachedAccountAuth ca = ACCOUNT_CACHE.get(active.id);
                        if (ca == null) {
                            ca = new CachedAccountAuth();
                            ACCOUNT_CACHE.put(active.id, ca);
                        }
                        ca.projectId = proj;
                        ca.projectFetchedAtMs = System.currentTimeMillis();
                    }
                } catch (Exception ignored) {
                }
            }
            writeRawResponseWithEncoding(clientOut, status, ct, ce, respBytes);
        } finally {
            if (activeUpstream != null) {
                activeUpstream.compareAndSet(conn, null);
            }
            conn.disconnect();
        }
    }

    private static final class UpstreamResponse {
        final int status;
        final String contentType;
        final String contentEncoding;
        final byte[] bodyBytes;

        UpstreamResponse(int status, String contentType, String contentEncoding, byte[] bodyBytes) {
            this.status = status;
            this.contentType = contentType;
            this.contentEncoding = contentEncoding;
            this.bodyBytes = bodyBytes;
        }
    }

    private static UpstreamResponse executeGoogleRequestWithRetry(Context app,
                                                                    String method,
                                                                    String subPath,
                                                                    Map<String, String> headers,
                                                                    String bodyStr,
                                                                    AtomicReference<HttpURLConnection> activeUpstream,
                                                                    AtomicBoolean clientCancelled,
                                                                    boolean strictOAuthPassthrough) throws Exception {
        UpstreamConnectionResult up = openGoogleUpstream(
                app, method, subPath, headers, bodyStr, activeUpstream, clientCancelled, strictOAuthPassthrough);
        if (up.conn == null) {
            JSONObject err = new JSONObject();
            JSONObject inner = new JSONObject();
            inner.put("message", up.errorMessage);
            inner.put("code", up.status);
            err.put("error", inner);
            return new UpstreamResponse(up.status, "application/json; charset=utf-8", null,
                    err.toString().getBytes(StandardCharsets.UTF_8));
        }
        HttpURLConnection conn = up.conn;
        int status = up.status;
        try {
            String ct = conn.getContentType();
            if (ct == null || ct.isEmpty()) ct = "application/json; charset=utf-8";
            String ce = conn.getContentEncoding();
            InputStream in = (status >= 200 && status < 400) ? conn.getInputStream() : conn.getErrorStream();
            return new UpstreamResponse(status, ct, ce, readAllBytes(in));
        } finally {
            if (activeUpstream != null) {
                activeUpstream.compareAndSet(conn, null);
            }
            conn.disconnect();
        }
    }

    private static HttpURLConnection openGoogleConnection(String method,
                                                          String subPath,
                                                          Map<String, String> headers,
                                                          String bodyStr,
                                                          String accessToken) throws IOException {
        return openGoogleConnectionToHost(
                CLOUDCODE_HOSTS[0], method, subPath, headers, bodyStr, accessToken, false, false, null, null);
    }

    private static HttpURLConnection openGoogleConnectionToHost(String host,
                                                                String method,
                                                                String subPath,
                                                                Map<String, String> headers,
                                                                String bodyStr,
                                                                String accessToken) throws IOException {
        return openGoogleConnectionToHost(
                host, method, subPath, headers, bodyStr, accessToken, false, false, null, null);
    }

    private static HttpURLConnection openGoogleConnectionToHost(String host,
                                                                String method,
                                                                String subPath,
                                                                Map<String, String> headers,
                                                                String bodyStr,
                                                                String accessToken,
                                                                boolean strictOAuthPassthrough,
                                                                boolean forceClose,
                                                                AtomicReference<HttpURLConnection> activeUpstream,
                                                                AtomicBoolean clientCancelled) throws IOException {
        String targetUrl = host + (subPath.startsWith("/") ? subPath : ("/" + subPath));
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        applyKeepAliveSslFactory(conn);
        if (activeUpstream != null) {
            activeUpstream.set(conn);
        }
        if (clientCancelled != null && clientCancelled.get()) {
            if (activeUpstream != null) activeUpstream.compareAndSet(conn, null);
            conn.disconnect();
            throw new IOException("Client cancelled request");
        }
        conn.setRequestMethod(method);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(resolveReadTimeoutMs(subPath, false));
        if (forceClose) {
            conn.setRequestProperty("Connection", "close");
        }
        String incomingAuth = "";
        boolean hasContentType = false;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                if (k == null) continue;
                String kl = k.toLowerCase(Locale.US);
                if ("authorization".equals(kl)) {
                    incomingAuth = e.getValue() != null ? e.getValue() : "";
                    continue;
                }
                if ("content-type".equals(kl)) {
                    hasContentType = true;
                }
                if ("host".equals(kl) || "content-length".equals(kl) || "connection".equals(kl)
                        || "content-encoding".equals(kl) || "transfer-encoding".equals(kl)) {
                    continue;
                }
                conn.setRequestProperty(k, e.getValue());
            }
        }
        String effectiveAuth = resolveEffectiveAuthorizationHeader(incomingAuth, accessToken, strictOAuthPassthrough);
        if (!effectiveAuth.isEmpty()) {
            conn.setRequestProperty("Authorization", effectiveAuth);
        }
        if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
            if (!hasContentType) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            }
            conn.setDoOutput(true);
            byte[] bytes = bodyStr != null ? bodyStr.getBytes(StandardCharsets.UTF_8) : new byte[0];
            conn.setFixedLengthStreamingMode(bytes.length);
            if (bytes.length > 0) {
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                    os.flush();
                } catch (IOException e) {
                    if (activeUpstream != null) activeUpstream.compareAndSet(conn, null);
                    conn.disconnect();
                    throw e;
                }
            }
        }
        return conn;
    }

    static String stripProxyEpochPrefix(String subPath) {
        if (subPath == null || subPath.isEmpty()) {
            return "/";
        }
        if (subPath.startsWith("/s") && subPath.length() > 2) {
            int i = 2;
            while (i < subPath.length() && Character.isDigit(subPath.charAt(i))) {
                i++;
            }
            if (i > 2) {
                if (i == subPath.length()) {
                    return "/";
                }
                if (subPath.charAt(i) == '/') {
                    return subPath.substring(i);
                }
            }
        }
        return subPath;
    }

    static String extractProjectIdFromLoadCodeAssist(JSONObject lca) {
        if (lca == null) {
            return "";
        }
        JSONObject obj = lca.optJSONObject("cloudaicompanionProject");
        if (obj != null) {
            return obj.optString("id", "").trim();
        }
        return lca.optString("cloudaicompanionProject", "").trim();
    }

    static String maybeRewriteProjectInJson(String bodyStr, String activeProjectId, String subPath) {
        return maybeRewriteProjectInJson(bodyStr, activeProjectId, subPath, false);
    }

    static String maybeRewriteProjectInJson(String bodyStr,
                                            String activeProjectId,
                                            String subPath,
                                            boolean strictOAuthPassthrough) {
        if (strictOAuthPassthrough || bodyStr == null || bodyStr.isEmpty()
                || activeProjectId == null || activeProjectId.isEmpty()) {
            return bodyStr;
        }
        if (subPath != null && subPath.contains("loadCodeAssist")) {
            return bodyStr;
        }
        String bare = activeProjectId.startsWith("projects/")
                ? activeProjectId.substring("projects/".length()).trim()
                : activeProjectId.trim();
        if (bare.isEmpty()) {
            return bodyStr;
        }
        try {
            JSONObject obj = new JSONObject(bodyStr);
            if (obj.has("project")) {
                String cur = obj.optString("project", "");
                String replacement = cur.startsWith("projects/") ? ("projects/" + bare) : bare;
                if (!replacement.equals(cur)) {
                    obj.put("project", replacement);
                    return obj.toString();
                }
            }
        } catch (Exception ignored) {
        }
        return bodyStr;
    }

    private static String resolveAccessToken(Context app,
                                             GoogleAccountPool.AccountEntry acct,
                                             boolean forceRefresh) {
        if (acct == null) return "";
        long now = System.currentTimeMillis();
        CachedAccountAuth cached = ACCOUNT_CACHE.get(acct.id);
        if (!forceRefresh && cached != null && !cached.accessToken.isEmpty()
                && (cached.expiryMs - TOKEN_REFRESH_MARGIN_MS) > now) {
            return cached.accessToken;
        }
        synchronized (AUTH_REFRESH_LOCK) {
            now = System.currentTimeMillis();
            cached = ACCOUNT_CACHE.get(acct.id);
            if (!forceRefresh && cached != null && !cached.accessToken.isEmpty()
                    && (cached.expiryMs - TOKEN_REFRESH_MARGIN_MS) > now) {
                return cached.accessToken;
            }
            try {
                RemoteAuthClient.TokenRefreshOutcome out =
                        RemoteAuthClient.refreshTokenFromStoreJson(app, acct.tokenJson, forceRefresh);
                if (out != null && !out.accessToken.isEmpty()) {
                    if (cached == null) {
                        cached = new CachedAccountAuth();
                        ACCOUNT_CACHE.put(acct.id, cached);
                    }
                    cached.accessToken = out.accessToken;
                    cached.expiryMs = out.expiryMs;
                    if (!out.updatedTokenJson.isEmpty() && !out.updatedTokenJson.equals(acct.tokenJson)) {
                        GoogleAccountManager.updateAccountTokenJson(app, acct.id, out.updatedTokenJson);
                    }
                    return out.accessToken;
                }
            } catch (Exception e) {
                Log.w(TAG, "resolveAccessToken failed for " + acct.id + ": " + e.getMessage());
            }
            return "";
        }
    }

    private static String getCachedProjectId(String accountId) {
        CachedAccountAuth ca = ACCOUNT_CACHE.get(accountId);
        if (ca != null && !ca.projectId.isEmpty()
                && (System.currentTimeMillis() - ca.projectFetchedAtMs) < PROJECT_CACHE_TTL_MS) {
            return ca.projectId;
        }
        return "";
    }

    private static String resolveProjectId(Context app, String accountId, String accessToken) {
        String cached = getCachedProjectId(accountId);
        if (!cached.isEmpty()) return cached;
        synchronized (AUTH_REFRESH_LOCK) {
            cached = getCachedProjectId(accountId);
            if (!cached.isEmpty()) return cached;
            String lcaBody = "{\"metadata\":{\"ideType\":\"ANTIGRAVITY\",\"platform\":\"PLATFORM_UNSPECIFIED\",\"pluginType\":\"GEMINI\"}}";
            HttpURLConnection conn = null;
            try {
                conn = openGoogleConnection("POST", "/v1internal:loadCodeAssist", null, lcaBody, accessToken);
                int code = conn.getResponseCode();
                if ((code == 404 || code >= 500) && CLOUDCODE_HOSTS.length > 1) {
                    conn.disconnect();
                    conn = openGoogleConnectionToHost(CLOUDCODE_HOSTS[1], "POST", "/v1internal:loadCodeAssist", null, lcaBody, accessToken);
                    code = conn.getResponseCode();
                }
                if (code >= 200 && code < 300) {
                    byte[] bytes = readAllBytes(conn.getInputStream());
                    String ce = conn.getContentEncoding();
                    byte[] plain = isGzipped(ce) ? gunzip(bytes) : bytes;
                    JSONObject lca = new JSONObject(new String(plain, StandardCharsets.UTF_8));
                    String proj = extractProjectIdFromLoadCodeAssist(lca);
                    if (!proj.isEmpty()) {
                        CachedAccountAuth ca = ACCOUNT_CACHE.get(accountId);
                        if (ca == null) {
                            ca = new CachedAccountAuth();
                            ACCOUNT_CACHE.put(accountId, ca);
                        }
                        ca.projectId = proj;
                        ca.projectFetchedAtMs = System.currentTimeMillis();
                        return proj;
                    }
                } else {
                    Log.w(TAG, "resolveProjectId HTTP " + code + " for account " + accountId);
                }
            } catch (Exception e) {
                Log.w(TAG, "resolveProjectId failed for account " + accountId + ": " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
            return "";
        }
    }

    private static byte[] maybeGunzip(byte[] raw, Map<String, String> headers) throws IOException {
        if (raw == null || raw.length == 0 || headers == null) return raw;
        String ce = null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if ("content-encoding".equalsIgnoreCase(e.getKey())) {
                ce = e.getValue();
                break;
            }
        }
        return isGzipped(ce) ? gunzip(raw) : raw;
    }

    private static boolean isGzipped(String contentEncoding) {
        return contentEncoding != null && contentEncoding.toLowerCase(Locale.US).contains("gzip");
    }

    static final class DecompressedPayloadTooLargeException extends IOException {
        DecompressedPayloadTooLargeException(String message) {
            super(message);
        }
    }

    static byte[] gunzip(byte[] compressed) throws IOException {
        return gunzip(compressed, MAX_DECOMPRESSED_BYTES);
    }

    static byte[] gunzip(byte[] compressed, int maxBytes) throws IOException {
        if (compressed == null || compressed.length == 0) {
            return new byte[0];
        }
        int limit = maxBytes > 0 ? maxBytes : MAX_DECOMPRESSED_BYTES;
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = gis.read(buf)) != -1) {
                if (n > limit - total) {
                    throw new DecompressedPayloadTooLargeException(
                            "Decompressed payload exceeds maximum size (" + limit + " bytes)");
                }
                out.write(buf, 0, n);
                total += n;
            }
            return out.toByteArray();
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        try (InputStream is = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                if (n > MAX_DECOMPRESSED_BYTES - total) {
                    throw new IOException("Upstream response body exceeds maximum size ("
                            + MAX_DECOMPRESSED_BYTES + " bytes)");
                }
                out.write(buf, 0, n);
                total += n;
            }
            return out.toByteArray();
        }
    }

    private static String readUtf8(InputStream in) throws IOException {
        return new String(readAllBytes(in), StandardCharsets.UTF_8);
    }

    private static void writeRawResponse(OutputStream out, int status, String contentType, byte[] body) throws IOException {
        writeRawResponseWithEncoding(out, status, contentType, null, body);
    }

    private static void writeRawResponseWithEncoding(OutputStream out, int status, String contentType,
                                                     String contentEncoding, byte[] body) throws IOException {
        String ct = (contentType == null || contentType.isEmpty()) ? "application/json; charset=utf-8" : contentType;
        byte[] payload = body != null ? body : new byte[0];
        String reason = (status >= 200 && status < 300)
                ? "OK"
                : (status == 413 ? "Payload Too Large" : "Error");
        String hdr = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + ct + "\r\n"
                + (contentEncoding != null && !contentEncoding.isEmpty()
                        ? ("Content-Encoding: " + contentEncoding + "\r\n") : "")
                + "Content-Length: " + payload.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        out.write(payload);
        out.flush();
    }

    private static void writeHttpJsonError(OutputStream out, int status, String message) throws IOException {
        JSONObject err = new JSONObject();
        try {
            JSONObject inner = new JSONObject();
            inner.put("message", message);
            inner.put("code", status);
            err.put("error", inner);
        } catch (Exception ignored) {
        }
        writeRawResponse(out, status, "application/json; charset=utf-8",
                err.toString().getBytes(StandardCharsets.UTF_8));
    }

    static SSLSocketFactory createPinnedSslSocketFactory(InputStream pemStream) throws Exception {
        if (pemStream == null) {
            throw new IllegalArgumentException("Certificate input stream is null");
        }
        Certificate cert = CertificateFactory.getInstance("X.509").generateCertificate(pemStream);
        if (!(cert instanceof X509Certificate)) {
            throw new CertificateException("Bundled core certificate is not an X.509 certificate");
        }
        final X509Certificate pinnedCert = (X509Certificate) cert;
        final byte[] expectedDigest = MessageDigest.getInstance("SHA-256").digest(pinnedCert.getEncoded());

        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setCertificateEntry("agy_core_cert", pinnedCert);

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        X509TrustManager foundTm = null;
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) {
                foundTm = (X509TrustManager) tm;
                break;
            }
        }
        if (foundTm == null) {
            throw new IllegalStateException("No X509TrustManager available for pinned core certificate");
        }
        final X509TrustManager delegateTm = foundTm;
        TrustManager[] pinnedManagers = new TrustManager[]{
                new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType)
                            throws CertificateException {
                        throw new CertificateException("Client authentication is not supported");
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType)
                            throws CertificateException {
                        if (chain == null || chain.length == 0 || chain[0] == null) {
                            throw new CertificateException("Empty server certificate chain");
                        }
                        delegateTm.checkServerTrusted(chain, authType);
                        try {
                            byte[] actualDigest = MessageDigest.getInstance("SHA-256")
                                    .digest(chain[0].getEncoded());
                            if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
                                throw new CertificateException("Server certificate pin mismatch");
                            }
                        } catch (CertificateException ce) {
                            throw ce;
                        } catch (Exception e) {
                            throw new CertificateException("Failed to verify server certificate pin", e);
                        }
                    }

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[]{pinnedCert};
                    }
                }
        };
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, pinnedManagers, new SecureRandom());
        return sc.getSocketFactory();
    }

    private static SSLSocketFactory getLoopbackSslFactory(Context context) throws Exception {
        SSLSocketFactory cached = loopbackSslFactory;
        if (cached != null) return cached;
        if (context == null) {
            throw new IllegalStateException("Context required to load bundled agy_core_cert");
        }
        synchronized (CloudCodeHybridProxy.class) {
            if (loopbackSslFactory != null) return loopbackSslFactory;
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            int resId = app.getResources().getIdentifier("agy_core_cert", "raw", app.getPackageName());
            if (resId == 0) {
                throw new IOException("Bundled core certificate raw/agy_core_cert is missing");
            }
            try (InputStream certIn = app.getResources().openRawResource(resId)) {
                loopbackSslFactory = createPinnedSslSocketFactory(certIn);
            }
            return loopbackSslFactory;
        }
    }
}
