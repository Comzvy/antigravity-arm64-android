package com.agy.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.agy.ai.AiModelManager;
import com.agy.ai.AiProfileHealth;
import com.agy.ai.AiProfileStore;
import com.agy.ai.CloudCodeHybridProxy;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Coordinates seamless Android BYOK / Custom API Key activation on a paired Remote Desktop
 * session for both user-selectable modes:
 * <ul>
 *   <li><b>Mode A ({@code loopback})</b>: 1-tap automatic push &amp; start of the single-file
 *       Node.js loopback proxy ({@code 127.0.0.1:45169}) over the encrypted Remote Control relay,
 *       followed by runtime {@code SetCloudCodeURL}. Works over 5G, public Wi-Fi, or any network.</li>
 *   <li><b>Mode B ({@code lan})</b>: Zero Desktop files — starts an isolated, random-token-gated
 *       {@link RemoteByokLanServer} on Android ({@code 0.0.0.0:0}) delegating to
 *       {@link CloudCodeHybridProxy} with {@code strictOAuthPassthrough = true}, and calls
 *       {@code SetCloudCodeURL} with the LAN / Hotspot / Tailscale bridge URL.</li>
 * </ul>
 *
 * <p><b>Lifecycle &amp; Security Guarantees:</b>
 * <ul>
 *   <li>NEVER resets {@code SetCloudCodeURL} to {@code ""} — ALWAYS resets to
 *       {@link #DEFAULT_CLOUDCODE_RESET_URL} ({@code https://daily-cloudcode-pa.googleapis.com}).</li>
 *   <li>NEVER includes API keys, OAuth tokens, raw config JSON, or unredacted LAN path tokens in
 *       state JSON, JS callbacks, or diagnostic messages.</li>
 * </ul>
 */
public final class RemoteByokCoordinator {

    private static final String TAG = "RemoteByokCoordinator";

    /**
     * Canonical Google CloudCode reset URL.
     * CRITICAL: NEVER reset {@code SetCloudCodeURL} with {@code ""} (empty string breaks
     * Desktop's {@code StandaloneAuthProvider.GetEndpointURL}).
     */
    public static final String DEFAULT_CLOUDCODE_RESET_URL = CloudCodeHybridProxy.DEFAULT_CLOUDCODE_URL;

    public static final int DESKTOP_LOOPBACK_PORT = 45169;
    public static final String DESKTOP_LOOPBACK_CLOUDCODE_URL =
            "http://127.0.0.1:" + DESKTOP_LOOPBACK_PORT + "/cloudcode";

    static final String PROXY_ASSET_PATH = "remote/byok-proxy.mjs";
    static final String DESKTOP_SUBDIR = "agy-remote-byok";
    static final String DESKTOP_PROXY_FILENAME = "proxy.mjs";
    static final String DESKTOP_CONFIG_FILENAME = "config.json";
    static final String DESKTOP_LAUNCHER_FILENAME = "launcher.mjs";

    static final String RPC_SET_CLOUD_CODE_URL =
            "/exa.language_server_pb.LanguageServerService/SetCloudCodeURL";
    static final String RPC_GET_STANDALONE_DIR =
            "/exa.language_server_pb.LanguageServerService/GetStandaloneDir";
    static final String RPC_WRITE_FILE =
            "/exa.language_server_pb.LanguageServerService/WriteFile";
    static final String RPC_CREATE_TERMINAL =
            "/exa.language_server_pb.LanguageServerService/CreateTerminal";
    static final String RPC_SEND_TERMINAL_INPUT =
            "/exa.language_server_pb.LanguageServerService/SendTerminalInput";
    static final String RPC_STREAM_TERMINAL_OUTPUT =
            "/exa.language_server_pb.LanguageServerService/StreamTerminalOutput";
    static final String RPC_CLOSE_TERMINAL =
            "/exa.language_server_pb.LanguageServerService/CloseTerminal";

    static final int RESET_RPC_TIMEOUT_MS = 3_000;
    static final int TERMINAL_READY_TIMEOUT_MS = 12_000;
    private static final int MAX_TERMINAL_OUTPUT_CHARS = 64 * 1024;

    private static final String AI_PREFS_NAME = "agy_ai_models_prefs";
    private static final String AI_KEY_SLOT_MAP_JSON = "byok_slot_map_v1";

    private static final Pattern BEARER_REDACT_RE =
            Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._~+/-]+=*");
    private static final Pattern KEY_PREFIX_REDACT_RE =
            Pattern.compile("\\b(sk-[A-Za-z0-9_-]{8,}|AIza[0-9A-Za-z_-]{16,}|ya29\\.[0-9A-Za-z._-]{10,}|gsk_[0-9A-Za-z_-]{10,}|xai-[0-9A-Za-z_-]{10,})\\b");

    public interface StateCallback {
        String getConnectedDesktopUuid();
        void onByokStateChanged(String stateJson, boolean triggerUserStatusRefresh);
        void onByokRequestResult(String requestId, String stateJson, boolean triggerUserStatusRefresh);
    }

    /** Outcome parsed from Desktop terminal provisioning output. */
    static final class TerminalLaunchOutcome {
        final boolean ready;
        final boolean terminalError;
        final String code;
        final String detail;
        final int reportedModelCount;
        final boolean boqBlocked;

        TerminalLaunchOutcome(boolean ready, boolean terminalError, String code,
                              String detail, int reportedModelCount) {
            this(ready, terminalError, code, detail, reportedModelCount, false);
        }

        TerminalLaunchOutcome(boolean ready, boolean terminalError, String code,
                              String detail, int reportedModelCount, boolean boqBlocked) {
            this.ready = ready;
            this.terminalError = terminalError;
            this.code = code != null ? code : "";
            this.detail = detail != null ? detail : "";
            this.reportedModelCount = reportedModelCount;
            this.boqBlocked = boqBlocked;
        }
    }

    private final Context appContext;
    private final RemoteRelayClient relayClient;
    private final StateCallback callback;
    private final RemoteByokLanServer lanServer;
    private final ExecutorService workerExecutor;

    private final Object stateLock = new Object();
    private final AtomicLong jobTokenSeq = new AtomicLong(0L);
    /** 0 when idle; otherwise the unique monotonic token of the currently active worker job. */
    private final AtomicLong activeJobToken = new AtomicLong(0L);
    private final AtomicReference<Future<?>> activeWorkerFuture = new AtomicReference<Future<?>>(null);
    private final AtomicLong sessionGen = new AtomicLong(0L);
    private volatile boolean destroyed = false;

    private boolean enabled = false;
    private boolean active = false;
    private String activeTargetUuid = "";
    private String activeRedactedUrl = "";
    private String status = "idle";
    private String message = "";
    private boolean boqBlocked = false;

    public RemoteByokCoordinator(Context context,
                                 RemoteRelayClient relayClient,
                                 StateCallback callback) {
        this(context, relayClient, callback, null);
    }

    /** Package-private constructor allowing unit tests to inject a custom {@link RemoteByokLanServer}. */
    RemoteByokCoordinator(Context context,
                          RemoteRelayClient relayClient,
                          StateCallback callback,
                          RemoteByokLanServer customLanServer) {
        this.appContext = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        this.relayClient = relayClient;
        this.callback = callback;
        this.lanServer = customLanServer != null ? customLanServer : new RemoteByokLanServer(this.appContext);
        this.workerExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "AgyRemoteByokWorker");
                t.setDaemon(true);
                return t;
            }
        });
    }

    private boolean isBusy() {
        return activeJobToken.get() != 0L;
    }

    private void releaseBusyToken(long jobToken) {
        if (jobToken != 0L) {
            activeJobToken.compareAndSet(jobToken, 0L);
        }
    }

    RemoteByokLanServer getLanServerForTest() {
        return lanServer;
    }

    boolean isBusyForTest() {
        return isBusy();
    }

    /** Returns the current UI-safe state JSON (guaranteed secret-free). */
    public String getStateJson() {
        return buildCurrentStateJson(true, null);
    }

    /**
     * Persists updated Remote BYOK preferences ({@code mode}, {@code autoSync},
     * {@code lanHostOverride}) and returns the updated state JSON.
     */
    public String savePrefsJson(String prefsJson) {
        RemoteDesktopManager.ByokPrefsUpdateResult res =
                RemoteDesktopManager.saveByokPrefsJson(appContext, prefsJson);
        if (!res.ok) {
            return buildCurrentStateJson(false, res.error);
        }
        String stateJson = buildCurrentStateJson(true, null);
        notifyStateChanged(stateJson, false);
        return stateJson;
    }

    /**
     * Starts an asynchronous enable / re-sync operation on the currently connected Desktop.
     * Optional {@code mode}, {@code autoSync}, and {@code lanHostOverride} overrides inside
     * {@code optionsJson} are validated and persisted before enabling.
     */
    public void enableAsync(final String optionsJson, final String requestId) {
        final String reqId = requestId != null ? requestId : "";
        if (destroyed) {
            notifyRequestResult(reqId, buildCurrentStateJson(false, "Remote session is closed."), false);
            return;
        }
        if (optionsJson != null && !optionsJson.trim().isEmpty()) {
            RemoteDesktopManager.ByokPrefsUpdateResult prefRes =
                    RemoteDesktopManager.saveByokPrefsJson(appContext, optionsJson);
            if (!prefRes.ok) {
                String errJson = buildCurrentStateJson(false, prefRes.error);
                notifyRequestResult(reqId, errJson, false);
                return;
            }
        }
        final long myJobToken = jobTokenSeq.incrementAndGet();
        if (!activeJobToken.compareAndSet(0L, myJobToken)) {
            String busyJson = buildCurrentStateJson(false, "Sync already in progress.");
            notifyRequestResult(reqId, busyJson, false);
            return;
        }

        final RemoteDesktopManager.ByokPrefs prefs = RemoteDesktopManager.getByokPrefs(appContext);
        final String targetUuid;
        final long myGen;
        synchronized (stateLock) {
            if (destroyed) {
                releaseBusyToken(myJobToken);
                notifyRequestResult(reqId, buildCurrentStateJson(false, "Remote session is closed."), false);
                return;
            }
            myGen = sessionGen.get();
            targetUuid = getConnectedDesktopUuidSafe();
            status = "syncing";
            message = RemoteDesktopManager.BYOK_MODE_LAN.equals(prefs.mode)
                    ? "Starting Direct LAN bridge on Android..."
                    : "Syncing Android API keys to Desktop loopback proxy...";
            boqBlocked = false;
        }
        notifyStateChanged(buildCurrentStateJson(true, null), false);

        try {
            final AtomicReference<Future<?>> selfFuture = new AtomicReference<Future<?>>(null);
            Future<?> submitted = workerExecutor.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        runEnableFlow(targetUuid, prefs, reqId, myGen, myJobToken);
                    } catch (Throwable t) {
                        // Capture active token BEFORE finishEnableFailure stops lanServer
                        String activeTok = lanServer.getActiveToken();
                        String safeMsg = redactDiagnosticMessage(
                                t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(),
                                activeTok);
                        finishEnableFailure(reqId, "Failed to enable Android API keys: " + safeMsg, false, myGen, myJobToken);
                    } finally {
                        Future<?> f = selfFuture.get();
                        if (f != null) {
                            activeWorkerFuture.compareAndSet(f, null);
                        }
                    }
                }
            });
            selfFuture.set(submitted);
            activeWorkerFuture.set(submitted);
        } catch (RejectedExecutionException rejected) {
            // destroy() shut the worker down between the CAS above and this submit: never leave
            // busy state held (which would permanently wedge every later enable attempt).
            releaseBusyToken(myJobToken);
            notifyRequestResult(reqId, buildCurrentStateJson(false, "Remote session is closed."), false);
        }
    }

    /**
     * Starts an asynchronous disable operation: resets Desktop's {@code SetCloudCodeURL} back to
     * {@link #DEFAULT_CLOUDCODE_RESET_URL} and stops {@link RemoteByokLanServer} if running.
     */
    public void disableAsync(final String requestId) {
        final String reqId = requestId != null ? requestId : "";
        if (destroyed) {
            lanServer.stop();
            notifyRequestResult(reqId, buildCurrentStateJson(true, null), false);
            return;
        }
        final long myJobToken = jobTokenSeq.incrementAndGet();
        if (!activeJobToken.compareAndSet(0L, myJobToken)) {
            notifyRequestResult(reqId, buildCurrentStateJson(false, "Operation already in progress."), false);
            return;
        }
        final long disableGen = sessionGen.incrementAndGet();

        final String targetUuid;
        synchronized (stateLock) {
            if (destroyed) {
                releaseBusyToken(myJobToken);
                lanServer.stop();
                notifyRequestResult(reqId, buildCurrentStateJson(true, null), false);
                return;
            }
            String connected = getConnectedDesktopUuidSafe();
            targetUuid = !connected.isEmpty() ? connected : activeTargetUuid;
            status = "disabling";
            message = "Restoring Desktop to default Google CloudCode endpoint...";
        }
        notifyStateChanged(buildCurrentStateJson(true, null), false);

        try {
            final AtomicReference<Future<?>> selfFuture = new AtomicReference<Future<?>>(null);
            Future<?> submitted = workerExecutor.submit(new Runnable() {
                @Override
                public void run() {
                    boolean resetOk = true;
                    String errMessage = "";
                    try {
                        lanServer.stop();
                        if (targetUuid != null && !targetUuid.isEmpty() && relayClient != null) {
                            RemoteRelayClient.UnaryResult res = callSetCloudCodeUrl(
                                    targetUuid, DEFAULT_CLOUDCODE_RESET_URL, 10_000);
                            if (!res.ok) {
                                resetOk = false;
                                errMessage = redactDiagnosticMessage(
                                        res.errorText != null ? res.errorText : ("HTTP " + res.status), "");
                            }
                        }
                    } catch (Throwable t) {
                        resetOk = false;
                        errMessage = redactDiagnosticMessage(
                                t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(), "");
                    } finally {
                        Future<?> f = selfFuture.get();
                        if (f != null) {
                            activeWorkerFuture.compareAndSet(f, null);
                        }
                        boolean stillCurrent = !destroyed && sessionGen.get() == disableGen;
                        synchronized (stateLock) {
                            if (stillCurrent) {
                                enabled = false;
                                active = false;
                                activeTargetUuid = "";
                                activeRedactedUrl = "";
                                boqBlocked = false;
                                status = resetOk ? "idle" : "error";
                                message = resetOk
                                        ? "Disabled. Desktop restored to default Google CloudCode."
                                        : ("Stopped local bridge, but Desktop URL reset failed: " + errMessage);
                            }
                        }
                        releaseBusyToken(myJobToken);
                        if (stillCurrent) {
                            String finalState = buildCurrentStateJson(resetOk, null);
                            notifyStateChanged(finalState, true);
                            notifyRequestResult(reqId, finalState, true);
                        }
                    }
                }
            });
            selfFuture.set(submitted);
            activeWorkerFuture.set(submitted);
        } catch (RejectedExecutionException rejected) {
            lanServer.stop();
            releaseBusyToken(myJobToken);
            notifyRequestResult(reqId, buildCurrentStateJson(false, "Remote session is closed."), false);
        }
    }

    /**
     * Called by {@link RemoteSessionHost} after a Desktop connection is established cleanly.
     * If {@code autoSync == true} and enabled Android BYOK profiles exist, automatically enables
     * the preferred Remote BYOK mode.
     */
    public void onDesktopConnected(final String uuid) {
        if (destroyed || uuid == null || uuid.trim().isEmpty()) {
            return;
        }
        synchronized (stateLock) {
            if (!uuid.equals(activeTargetUuid)) {
                enabled = false;
                active = false;
                activeTargetUuid = "";
                activeRedactedUrl = "";
                boqBlocked = false;
                status = "idle";
                message = "";
            }
        }
        notifyStateChanged(buildCurrentStateJson(true, null), false);

        RemoteDesktopManager.ByokPrefs prefs = RemoteDesktopManager.getByokPrefs(appContext);
        if (prefs.autoSync && hasEnabledAndroidProfilesForAutoSync()) {
            enableAsync(null, "");
        }
    }

    /** Pushes the current state snapshot to the Remote WebView (e.g. on {@code onPageFinished}). */
    public void broadcastCurrentState() {
        if (destroyed) {
            return;
        }
        notifyStateChanged(buildCurrentStateJson(true, null), false);
    }

    /**
     * Immediately stops the LAN bridge and, if Remote BYOK was active on {@code prevUuid},
     * issues a bounded ({@value #RESET_RPC_TIMEOUT_MS}ms) {@code SetCloudCodeURL} reset back to
     * {@link #DEFAULT_CLOUDCODE_RESET_URL} on an independent daemon thread so
     * {@code bgExecutor.shutdownNow()} never aborts the cleanup.
     */
    public void resetOnDisconnectOrSwitch(final String prevUuid) {
        // Monotonic generation invalidates any in-flight enableAsync job immediately
        sessionGen.incrementAndGet();
        final boolean wasBusy = activeJobToken.getAndSet(0L) != 0L;
        Future<?> runningTask = activeWorkerFuture.getAndSet(null);
        if (runningTask != null) {
            runningTask.cancel(true);
        }
        final String targetToReset;
        final boolean shouldResetDesktop;
        synchronized (stateLock) {
            String candidate = (prevUuid != null && !prevUuid.trim().isEmpty())
                    ? prevUuid.trim() : activeTargetUuid;
            shouldResetDesktop = (active || wasBusy) && candidate != null && !candidate.isEmpty();
            targetToReset = candidate != null ? candidate : "";
            enabled = false;
            active = false;
            activeTargetUuid = "";
            activeRedactedUrl = "";
            boqBlocked = false;
            status = "idle";
            message = "";
        }
        lanServer.stop();

        if (shouldResetDesktop && relayClient != null) {
            launchBoundedResetThread(targetToReset);
        }
    }

    /** Tears down coordinator resources on {@link RemoteSessionHost#destroy()}. */
    public void destroy(final String prevUuid) {
        destroyed = true;
        resetOnDisconnectOrSwitch(prevUuid);
        workerExecutor.shutdownNow();
    }

    long getSessionGenerationForTest() {
        return sessionGen.get();
    }

    boolean isStaleGeneration(long expectedGen, String expectedTargetUuid) {
        if (destroyed || sessionGen.get() != expectedGen) {
            return true;
        }
        if (expectedTargetUuid != null && !expectedTargetUuid.isEmpty()) {
            String current = getConnectedDesktopUuidSafe();
            if (!expectedTargetUuid.equals(current)) {
                return true;
            }
        }
        return false;
    }

    private void abortStaleEnable(String requestId,
                                  String staleTargetUuid,
                                  boolean resetDesktopUrl,
                                  long myJobToken,
                                  String startedLanToken) {
        if (startedLanToken != null && !startedLanToken.isEmpty()) {
            lanServer.stopIfTokenMatches(startedLanToken);
        }
        if (resetDesktopUrl && staleTargetUuid != null && !staleTargetUuid.isEmpty() && relayClient != null) {
            launchBoundedResetThread(staleTargetUuid);
        }
        releaseBusyToken(myJobToken);
        if (!destroyed && requestId != null && !requestId.isEmpty()) {
            notifyRequestResult(requestId, buildCurrentStateJson(false, "Session changed; cancelled sync."), false);
        }
    }

    private void launchBoundedResetThread(final String targetUuid) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    RemoteRelayClient.UnaryResult res = callSetCloudCodeUrl(
                            targetUuid, DEFAULT_CLOUDCODE_RESET_URL, RESET_RPC_TIMEOUT_MS);
                    if (!res.ok) {
                        logWarn("Desktop SetCloudCodeURL reset warning for " + targetUuid
                                + ": " + res.status + " " + res.errorText);
                    } else {
                        logInfo("Restored Desktop " + targetUuid + " to default CloudCode URL.");
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "AgyRemoteByokReset");
        t.setDaemon(true);
        t.start();
    }

    private void runEnableFlow(String targetUuid,
                               RemoteDesktopManager.ByokPrefs prefs,
                               String requestId,
                               long myGen,
                               long myJobToken) throws Exception {
        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
            return;
        }
        if (targetUuid == null || targetUuid.isEmpty()) {
            finishEnableFailure(requestId, "Not connected to a Remote Desktop session.", false, myGen, myJobToken);
            return;
        }
        if (relayClient == null) {
            finishEnableFailure(requestId, "Remote relay client unavailable.", false, myGen, myJobToken);
            return;
        }

        int configuredModels = countConfiguredAndroidModels();
        if (configuredModels <= 0) {
            finishEnableFailure(
                    requestId,
                    "No enabled Android API Key models found. Configure and enable an API key in Local Android -> Settings -> AI Models & API Keys first.",
                    false,
                    myGen,
                    myJobToken);
            return;
        }

        if (RemoteDesktopManager.BYOK_MODE_LAN.equals(prefs.mode)) {
            runLanEnableFlow(targetUuid, prefs, configuredModels, requestId, myGen, myJobToken);
        } else {
            runLoopbackEnableFlow(targetUuid, configuredModels, requestId, myGen, myJobToken);
        }
    }

    private void runLanEnableFlow(String targetUuid,
                                  RemoteDesktopManager.ByokPrefs prefs,
                                  int configuredModels,
                                  String requestId,
                                  long myGen,
                                  long myJobToken) throws Exception {
        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
            return;
        }
        String selectedHost = prefs.lanHostOverride;
        if (selectedHost == null || selectedHost.isEmpty()) {
            List<String> detected = RemoteByokLanServer.detectReachableLanIps();
            if (!detected.isEmpty()) {
                selectedHost = detected.get(0);
            }
        }
        if (selectedHost == null || selectedHost.isEmpty()
                || !RemoteByokLanServer.isValidLanHost(selectedHost)) {
            lanServer.stop();
            finishEnableFailure(
                    requestId,
                    "No reachable Wi-Fi, Hotspot, or Tailscale IPv4 found. Connect to the same network, enter a Host/IP override (or 127.0.0.1 with adb reverse), or switch to Desktop Loopback mode.",
                    false,
                    myGen,
                    myJobToken);
            return;
        }

        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
            return;
        }
        // Pin listener to the exact local interface (127.0.0.1, Tailscale, or Wi-Fi IP) when
        // selectedHost resolves locally, falling back to 0.0.0.0 only for non-local hostnames.
        InetAddress localBind = RemoteByokLanServer.resolveLocalBindAddress(selectedHost);
        lanServer.setBindAddress(localBind);
        int port = lanServer.start();
        String token = lanServer.getActiveToken();
        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, token);
            return;
        }
        String actualUrl = RemoteByokLanServer.buildActualCloudCodeUrl(selectedHost, port, token);
        String redactedUrl = RemoteByokLanServer.buildRedactedCloudCodeUrl(selectedHost, port);
        if (actualUrl.isEmpty()) {
            lanServer.stopIfTokenMatches(token);
            finishEnableFailure(requestId, "Failed to construct valid LAN bridge URL.", false, myGen, myJobToken);
            return;
        }

        updateSyncProgress("Pointing Desktop to Android LAN bridge (" + redactedUrl + ")...", myGen);
        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, token);
            return;
        }
        RemoteRelayClient.UnaryResult setRes = callSetCloudCodeUrl(targetUuid, actualUrl, 15_000);
        if (isStaleGeneration(myGen, targetUuid)) {
            // If SetCloudCodeURL succeeded on a stale target, immediately restore default URL
            abortStaleEnable(requestId, targetUuid, setRes.ok, myJobToken, token);
            return;
        }
        if (!setRes.ok) {
            // Pass pre-captured `token` so diagnostic redaction still works after lanServer.stop()
            lanServer.stopIfTokenMatches(token);
            handleSetCloudCodeUrlFailure(setRes, requestId, false, myGen, myJobToken, token);
            return;
        }

        finishEnableSuccess(
                targetUuid,
                redactedUrl,
                "Direct LAN bridge active (" + configuredModels + " model"
                        + (configuredModels == 1 ? "" : "s") + " via " + redactedUrl + ").",
                requestId,
                myGen,
                myJobToken,
                token);
    }

    private void runLoopbackEnableFlow(String targetUuid,
                                       int configuredModels,
                                       String requestId,
                                       long myGen,
                                       long myJobToken) throws Exception {
        // Stop LAN server if switching from LAN -> Loopback
        lanServer.stop();
        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
            return;
        }

        // 1. Export Android config + slotMap inside Java ONLY (never through JS)
        byte[] configBytes = buildDesktopExportConfigBytes();
        byte[] proxyBytes = readProxyAssetBytes();
        if (proxyBytes == null || proxyBytes.length == 0) {
            finishEnableFailure(requestId, "Bundled Desktop loopback proxy asset is missing in APK.", false, myGen, myJobToken);
            return;
        }

        // 2. Discover Desktop standalone directory
        updateSyncProgress("Querying Desktop storage directory...", myGen);
        RemoteRelayClient.UnaryResult dirRes = relayClient.proxyCommandWithTimeout(
                targetUuid,
                RPC_GET_STANDALONE_DIR,
                buildUnaryJsonHeaders(),
                "{}".getBytes(StandardCharsets.UTF_8),
                12_000);
        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
            return;
        }
        if (!dirRes.ok) {
            boolean blocked = isBoqBlockedResult(dirRes);
            String err = redactDiagnosticMessage(
                    dirRes.errorText != null ? dirRes.errorText : ("HTTP " + dirRes.status), "");
            finishEnableFailure(requestId,
                    blocked ? buildBoqBlockedMessage(false)
                            : ("Failed to query Desktop directory (GetStandaloneDir): " + err),
                    blocked,
                    myGen,
                    myJobToken);
            return;
        }

        String standaloneDir = parseStandaloneDir(dirRes.payload);
        if (standaloneDir.isEmpty()) {
            finishEnableFailure(requestId, "Desktop returned an empty standaloneDir.", false, myGen, myJobToken);
            return;
        }
        boolean isWindows = isWindowsPath(standaloneDir);
        if (containsUnsafePathChars(standaloneDir, isWindows)) {
            finishEnableFailure(requestId, "Desktop returned an unsafe standaloneDir path.", false, myGen, myJobToken);
            return;
        }

        String initNonce = generateHexNonce(8);
        String runNonce = generateHexNonce(8);
        String dirFsPath = joinTargetDir(standaloneDir, DESKTOP_SUBDIR, isWindows);
        String proxyFsPath = joinTargetPath(standaloneDir, DESKTOP_SUBDIR, DESKTOP_PROXY_FILENAME, isWindows);
        String configFsPath = joinTargetPath(standaloneDir, DESKTOP_SUBDIR, DESKTOP_CONFIG_FILENAME, isWindows);
        String launcherFsPath = joinTargetPath(standaloneDir, DESKTOP_SUBDIR, DESKTOP_LAUNCHER_FILENAME, isWindows);

        String proxyUri = toFileUri(proxyFsPath, isWindows);
        String configUri = toFileUri(configFsPath, isWindows);
        String launcherUri = toFileUri(launcherFsPath, isWindows);
        byte[] launcherBytes = buildLauncherScript(DESKTOP_LOOPBACK_PORT, runNonce)
                .getBytes(StandardCharsets.UTF_8);

        // 3. Push non-secret proxy.mjs & launcher.mjs first, then lock agy-remote-byok dir (0700 / NTFS ACL)
        //    and verify Node >= 18 BEFORE plaintext API keys (config.json) are ever written to Desktop.
        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
            return;
        }
        updateSyncProgress("Preparing isolated Desktop proxy directory...", myGen);
        RemoteRelayClient.UnaryResult wProxy = callWriteFile(targetUuid, proxyUri, proxyBytes);
        if (!wProxy.ok) {
            handleStepRpcFailure("WriteFile(proxy.mjs)", wProxy, requestId, myGen, myJobToken);
            return;
        }
        RemoteRelayClient.UnaryResult wLaunch = callWriteFile(targetUuid, launcherUri, launcherBytes);
        if (!wLaunch.ok) {
            handleStepRpcFailure("WriteFile(launcher.mjs)", wLaunch, requestId, myGen, myJobToken);
            return;
        }
        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
            return;
        }
        String initCmd = buildTerminalInitCommand(dirFsPath, launcherFsPath, isWindows, initNonce);
        TerminalLaunchOutcome initOutcome = runDesktopTerminalCommand(targetUuid, initCmd, initNonce);
        if (isStaleGeneration(myGen, targetUuid)) {
            abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
            return;
        }
        if (!initOutcome.ready) {
            String errMsg = initOutcome.boqBlocked
                    ? buildBoqBlockedMessage(false)
                    : formatTerminalLaunchError(initOutcome);
            finishEnableFailure(requestId, errMsg, initOutcome.boqBlocked, myGen, myJobToken);
            return;
        }

        // 4. Write config.json into the already-locked directory and start/reload 127.0.0.1:45169
        updateSyncProgress("Syncing Android API keys to Desktop loopback proxy...", myGen);
        RemoteRelayClient.UnaryResult wCfg = callWriteFile(targetUuid, configUri, configBytes);
        if (!wCfg.ok) {
            handleStepRpcFailure("WriteFile(config.json)", wCfg, requestId, myGen, myJobToken);
            return;
        }
        boolean proxyVerifiedReady = false;
        try {
            if (isStaleGeneration(myGen, targetUuid)) {
                wipeDesktopConfigQuietly(targetUuid, configUri);
                abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
                return;
            }
            updateSyncProgress("Starting Desktop loopback proxy on 127.0.0.1:" + DESKTOP_LOOPBACK_PORT + "...", myGen);
            TerminalLaunchOutcome launch = runDesktopTerminalLauncher(
                    targetUuid, configFsPath, launcherFsPath, isWindows, runNonce);
            if (isStaleGeneration(myGen, targetUuid)) {
                wipeDesktopConfigQuietly(targetUuid, configUri);
                abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
                return;
            }
            if (!launch.ready) {
                // Wipe config.json on ALL launch failures so API keys never linger when launch fails
                wipeDesktopConfigQuietly(targetUuid, configUri);
                String errMsg = launch.boqBlocked
                        ? buildBoqBlockedMessage(false)
                        : formatTerminalLaunchError(launch);
                finishEnableFailure(requestId, errMsg, launch.boqBlocked, myGen, myJobToken);
                return;
            }
            proxyVerifiedReady = true;

            // 5. Switch Desktop's CloudCodeURL at runtime to http://127.0.0.1:45169/cloudcode
            if (isStaleGeneration(myGen, targetUuid)) {
                abortStaleEnable(requestId, targetUuid, false, myJobToken, null);
                return;
            }
            updateSyncProgress("Activating Android API keys on Desktop...", myGen);
            RemoteRelayClient.UnaryResult setRes = callSetCloudCodeUrl(
                    targetUuid, DESKTOP_LOOPBACK_CLOUDCODE_URL, 15_000);
            if (isStaleGeneration(myGen, targetUuid)) {
                abortStaleEnable(requestId, targetUuid, setRes.ok, myJobToken, null);
                return;
            }
            if (!setRes.ok) {
                if (!isBoqBlockedResult(setRes)) {
                    wipeDesktopConfigQuietly(targetUuid, configUri);
                }
                handleSetCloudCodeUrlFailure(setRes, requestId, true, myGen, myJobToken, "");
                return;
            }

            int finalCount = launch.reportedModelCount > 0 ? launch.reportedModelCount : configuredModels;
            finishEnableSuccess(
                    targetUuid,
                    DESKTOP_LOOPBACK_CLOUDCODE_URL,
                    "Desktop loopback proxy active (" + finalCount + " model"
                            + (finalCount == 1 ? "" : "s") + " on 127.0.0.1:" + DESKTOP_LOOPBACK_PORT + ").",
                    requestId,
                    myGen,
                    myJobToken,
                    null);
        } catch (Throwable t) {
            if (!proxyVerifiedReady) {
                wipeDesktopConfigQuietly(targetUuid, configUri);
            }
            throw t;
        }
    }

    private void wipeDesktopConfigQuietly(String targetUuid, String configUri) {
        if (relayClient == null || targetUuid == null || targetUuid.isEmpty()
                || configUri == null || configUri.isEmpty()) {
            return;
        }
        try {
            callWriteFile(targetUuid, configUri, "{}\n".getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private TerminalLaunchOutcome runDesktopTerminalLauncher(final String targetUuid,
                                                             String configFsPath,
                                                             String launcherFsPath,
                                                             boolean isWindows,
                                                             final String runNonce) throws Exception {
        String cmd = buildTerminalLaunchCommand(configFsPath, launcherFsPath, isWindows, runNonce);
        return runDesktopTerminalCommand(targetUuid, cmd, runNonce);
    }

    private TerminalLaunchOutcome runDesktopTerminalCommand(final String targetUuid,
                                                            final String cmd,
                                                            final String runNonce) throws Exception {
        JSONObject createReq = new JSONObject();
        createReq.put("skipAdopt", true);
        RemoteRelayClient.UnaryResult createRes = relayClient.proxyCommandWithTimeout(
                targetUuid,
                RPC_CREATE_TERMINAL,
                buildUnaryJsonHeaders(),
                createReq.toString().getBytes(StandardCharsets.UTF_8),
                12_000);
        if (!createRes.ok) {
            String err = redactDiagnosticMessage(
                    createRes.errorText != null ? createRes.errorText : ("HTTP " + createRes.status), "");
            return new TerminalLaunchOutcome(false, true, "CREATE_TERMINAL_FAILED",
                    "CreateTerminal failed: " + err, 0, isBoqBlockedResult(createRes));
        }

        final String terminalId = parseTerminalId(createRes.payload);
        if (terminalId.isEmpty()) {
            return new TerminalLaunchOutcome(false, true, "CREATE_TERMINAL_FAILED",
                    "Desktop CreateTerminal returned empty terminalId.", 0, false);
        }

        final RemoteRelayClient.CancelHandle streamCancel = new RemoteRelayClient.CancelHandle();
        final CountDownLatch doneLatch = new CountDownLatch(1);
        final AtomicReference<TerminalLaunchOutcome> outcomeRef = new AtomicReference<TerminalLaunchOutcome>(null);
        final StringBuilder outputBuf = new StringBuilder();
        final ConnectFrameAccumulator frameAcc = new ConnectFrameAccumulator();

        Thread streamThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject streamReq = new JSONObject();
                    streamReq.put("terminalId", terminalId);
                    streamReq.put("resumeOffset", 0);
                    byte[] framedBody = encodeConnectJsonFrame(
                            streamReq.toString().getBytes(StandardCharsets.UTF_8));
                    Map<String, String> streamHeaders = new HashMap<String, String>();
                    streamHeaders.put("content-type", "application/connect+json");
                    streamHeaders.put("connect-protocol-version", "1");

                    relayClient.streamProxyCommand(
                            targetUuid,
                            RPC_STREAM_TERMINAL_OUTPUT,
                            streamHeaders,
                            framedBody,
                            new RemoteRelayClient.StreamListener() {
                                @Override
                                public void onChunk(byte[] payload, Map<String, String> headers) {
                                    // Detect embedded non-2xx upstream status in relay chunk headers
                                    TerminalLaunchOutcome hdrErr = parseStreamHeaderErrorOutcome(headers, payload);
                                    if (hdrErr != null) {
                                        outcomeRef.compareAndSet(null, hdrErr);
                                        streamCancel.cancel();
                                        doneLatch.countDown();
                                        return;
                                    }

                                    List<ConnectFrame> frames = frameAcc.feedFrames(payload);
                                    for (ConnectFrame frame : frames) {
                                        if (frame.isEndStream()) {
                                            TerminalLaunchOutcome endErr = parseEndStreamErrorOutcome(frame.json);
                                            if (endErr != null) {
                                                outcomeRef.compareAndSet(null, endErr);
                                                streamCancel.cancel();
                                                doneLatch.countDown();
                                                return;
                                            }
                                            continue;
                                        }
                                        String text = extractTerminalOutputText(frame.json);
                                        if (text.isEmpty()) {
                                            continue;
                                        }
                                        synchronized (outputBuf) {
                                            if (outputBuf.length() < MAX_TERMINAL_OUTPUT_CHARS) {
                                                outputBuf.append(text);
                                            }
                                            TerminalLaunchOutcome parsed = parseTerminalLaunchOutcome(
                                                    outputBuf.toString(), runNonce);
                                            if (parsed != null) {
                                                outcomeRef.compareAndSet(null, parsed);
                                                streamCancel.cancel();
                                                doneLatch.countDown();
                                                return;
                                            }
                                        }
                                    }
                                }

                                @Override
                                public void onDone() {
                                    doneLatch.countDown();
                                }

                                @Override
                                public void onError(int statusCode, int canonicalCode, String errorText) {
                                    if (!streamCancel.isCancelled()) {
                                        boolean blocked = isBoqBlockedResult(
                                                RemoteRelayClient.UnaryResult.error(statusCode, canonicalCode, errorText));
                                        outcomeRef.compareAndSet(null, new TerminalLaunchOutcome(
                                                false, true, "STREAM_ERROR",
                                                "Terminal output stream error (" + statusCode + "): "
                                                        + redactDiagnosticMessage(errorText, ""),
                                                0, blocked));
                                    }
                                    doneLatch.countDown();
                                }
                            },
                            streamCancel);
                } catch (Throwable t) {
                    if (!streamCancel.isCancelled()) {
                        outcomeRef.compareAndSet(null, new TerminalLaunchOutcome(
                                false, true, "STREAM_ERROR",
                                redactDiagnosticMessage(t.getMessage(), ""), 0, false));
                    }
                    doneLatch.countDown();
                }
            }
        }, "AgyRemoteByokTermStream");
        streamThread.setDaemon(true);
        streamThread.start();

        try {
            // Brief yield so StreamTerminalOutput subscribes before the command echoes/exits
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }

            JSONObject inputReq = new JSONObject();
            inputReq.put("terminalId", terminalId);
            inputReq.put("input", RelayCodec.base64Encode(cmd.getBytes(StandardCharsets.UTF_8)));
            inputReq.put("inputStreamId", UUID.randomUUID().toString());
            inputReq.put("inputOffset", 0);

            RemoteRelayClient.UnaryResult inputRes = relayClient.proxyCommandWithTimeout(
                    targetUuid,
                    RPC_SEND_TERMINAL_INPUT,
                    buildUnaryJsonHeaders(),
                    inputReq.toString().getBytes(StandardCharsets.UTF_8),
                    10_000);
            if (!inputRes.ok) {
                String err = redactDiagnosticMessage(
                        inputRes.errorText != null ? inputRes.errorText : ("HTTP " + inputRes.status), "");
                return new TerminalLaunchOutcome(false, true, "SEND_INPUT_FAILED",
                        "SendTerminalInput failed: " + err, 0, isBoqBlockedResult(inputRes));
            }

            doneLatch.await(TERMINAL_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            TerminalLaunchOutcome result = outcomeRef.get();
            if (result != null) {
                return result;
            }
            synchronized (outputBuf) {
                TerminalLaunchOutcome finalCheck = parseTerminalLaunchOutcome(outputBuf.toString(), runNonce);
                if (finalCheck != null) {
                    return finalCheck;
                }
            }
            return new TerminalLaunchOutcome(false, true, "START_TIMEOUT",
                    "Timed out waiting for Desktop loopback proxy to become ready on 127.0.0.1:"
                            + DESKTOP_LOOPBACK_PORT + ".",
                    0);
        } finally {
            streamCancel.cancel();
            closeTerminalQuietly(targetUuid, terminalId);
        }
    }

    private void closeTerminalQuietly(String targetUuid, String terminalId) {
        if (targetUuid == null || targetUuid.isEmpty() || terminalId == null || terminalId.isEmpty()) {
            return;
        }
        try {
            JSONObject req = new JSONObject();
            req.put("terminalId", terminalId);
            relayClient.proxyCommandWithTimeout(
                    targetUuid,
                    RPC_CLOSE_TERMINAL,
                    buildUnaryJsonHeaders(),
                    req.toString().getBytes(StandardCharsets.UTF_8),
                    RESET_RPC_TIMEOUT_MS);
        } catch (Throwable ignored) {
        }
    }

    private RemoteRelayClient.UnaryResult callWriteFile(String targetUuid, String uri, byte[] content)
            throws Exception {
        JSONObject req = new JSONObject();
        req.put("uri", uri);
        req.put("content", RelayCodec.base64Encode(content));
        req.put("overwrite", true);
        return relayClient.proxyCommandWithTimeout(
                targetUuid,
                RPC_WRITE_FILE,
                buildUnaryJsonHeaders(),
                req.toString().getBytes(StandardCharsets.UTF_8),
                20_000);
    }

    private RemoteRelayClient.UnaryResult callSetCloudCodeUrl(String targetUuid, String url, int timeoutMs)
            throws Exception {
        JSONObject req = new JSONObject();
        req.put("url", url);
        return relayClient.proxyCommandWithTimeout(
                targetUuid,
                RPC_SET_CLOUD_CODE_URL,
                buildUnaryJsonHeaders(),
                req.toString().getBytes(StandardCharsets.UTF_8),
                timeoutMs);
    }

    private void handleStepRpcFailure(String step,
                                      RemoteRelayClient.UnaryResult res,
                                      String requestId,
                                      long myGen,
                                      long myJobToken) {
        boolean blocked = isBoqBlockedResult(res);
        String err = redactDiagnosticMessage(
                res.errorText != null ? res.errorText : ("HTTP " + res.status), "");
        finishEnableFailure(
                requestId,
                blocked ? buildBoqBlockedMessage(false) : (step + " failed: " + err),
                blocked,
                myGen,
                myJobToken);
    }

    private void handleSetCloudCodeUrlFailure(RemoteRelayClient.UnaryResult res,
                                              String requestId,
                                              boolean proxyAlreadyRunningOnDesktop,
                                              long myGen,
                                              long myJobToken,
                                              String activeLanToken) {
        boolean blocked = isBoqBlockedResult(res);
        String tokenToRedact = (activeLanToken != null && !activeLanToken.isEmpty())
                ? activeLanToken
                : lanServer.getActiveToken();
        String err = redactDiagnosticMessage(
                res.errorText != null ? res.errorText : ("HTTP " + res.status),
                tokenToRedact);
        String msg = blocked
                ? buildBoqBlockedMessage(proxyAlreadyRunningOnDesktop)
                : ("Desktop SetCloudCodeURL failed: " + err);
        finishEnableFailure(requestId, msg, blocked, myGen, myJobToken);
    }

    private static String buildBoqBlockedMessage(boolean proxyAlreadyRunningOnDesktop) {
        if (proxyAlreadyRunningOnDesktop) {
            return "Google Remote Relay blocked runtime SetCloudCodeURL. Your keys are synced and running on Desktop 127.0.0.1:"
                    + DESKTOP_LOOPBACK_PORT
                    + " — launch Desktop once with CLOUD_CODE_URL=" + DESKTOP_LOOPBACK_CLOUDCODE_URL
                    + " antigravity.";
        }
        return "Google Remote Relay blocked runtime SetCloudCodeURL. Launch Desktop with CLOUD_CODE_URL="
                + DESKTOP_LOOPBACK_CLOUDCODE_URL + " antigravity.";
    }

    private void updateSyncProgress(String msg, long myGen) {
        synchronized (stateLock) {
            if (destroyed || sessionGen.get() != myGen) {
                return;
            }
            status = "syncing";
            message = msg != null ? msg : "";
        }
        notifyStateChanged(buildCurrentStateJson(true, null), false);
    }

    private void finishEnableSuccess(String targetUuid,
                                     String redactedUrl,
                                     String msg,
                                     String requestId,
                                     long myGen,
                                     long myJobToken,
                                     String startedLanToken) {
        boolean stale = false;
        synchronized (stateLock) {
            if (destroyed || sessionGen.get() != myGen
                    || (targetUuid != null && !targetUuid.equals(getConnectedDesktopUuidSafe()))) {
                stale = true;
            } else {
                enabled = true;
                active = true;
                activeTargetUuid = targetUuid;
                activeRedactedUrl = redactedUrl != null ? redactedUrl : "";
                boqBlocked = false;
                status = "active";
                message = msg != null ? msg : "";
            }
        }
        if (stale) {
            abortStaleEnable(requestId, targetUuid, true, myJobToken, startedLanToken);
            return;
        }
        releaseBusyToken(myJobToken);
        String stateJson = buildCurrentStateJson(true, null);
        notifyStateChanged(stateJson, true);
        notifyRequestResult(requestId, stateJson, true);
    }

    void finishEnableFailure(String requestId, String errMsg, boolean blocked, long myGen, long myJobToken) {
        boolean stale = false;
        synchronized (stateLock) {
            if (destroyed || sessionGen.get() != myGen) {
                stale = true;
            } else {
                enabled = false;
                active = false;
                activeTargetUuid = "";
                activeRedactedUrl = "";
                boqBlocked = blocked;
                status = "error";
                message = errMsg != null ? errMsg : "Failed to enable Android API keys.";
            }
        }
        if (!stale) {
            // Never leave an active LAN bridge listening after any enable failure or exception
            lanServer.stop();
        }
        releaseBusyToken(myJobToken);
        if (stale) {
            return;
        }
        String errStateJson = buildCurrentStateJson(false, null);
        notifyStateChanged(errStateJson, false);
        notifyRequestResult(requestId, errStateJson, false);
    }

    private void notifyStateChanged(String stateJson, boolean refreshUserStatus) {
        if (callback != null && !destroyed) {
            callback.onByokStateChanged(stateJson, refreshUserStatus);
        }
    }

    private void notifyRequestResult(String requestId, String stateJson, boolean refreshUserStatus) {
        if (callback != null && !destroyed && requestId != null && !requestId.isEmpty()) {
            callback.onByokRequestResult(requestId, stateJson, refreshUserStatus);
        }
    }

    private String getConnectedDesktopUuidSafe() {
        if (callback == null) {
            return "";
        }
        String u = callback.getConnectedDesktopUuid();
        return u != null ? u.trim() : "";
    }

    private byte[] buildDesktopExportConfigBytes() throws Exception {
        JSONObject liveCfg = AiModelManager.getConfig(appContext);
        JSONObject exportCfg = new JSONObject(liveCfg.toString());
        // Always enable BYOK inside the exported Desktop loopback config copy when user enables it
        exportCfg.put("enabled", true);

        JSONObject slotMap = new JSONObject();
        if (appContext != null) {
            try {
                SharedPreferences prefs = appContext.getSharedPreferences(AI_PREFS_NAME, Context.MODE_PRIVATE);
                String rawMap = prefs.getString(AI_KEY_SLOT_MAP_JSON, "{}");
                if (rawMap != null && !rawMap.trim().isEmpty()) {
                    slotMap = new JSONObject(rawMap);
                }
            } catch (Throwable ignored) {
            }
        }

        JSONObject wrapper = new JSONObject();
        wrapper.put("format", "agy-byok-desktop-state-v1");
        wrapper.put("version", 1);
        wrapper.put("config", exportCfg);
        wrapper.put("slotMap", slotMap);
        return (wrapper.toString(2) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private byte[] readProxyAssetBytes() {
        if (appContext == null) {
            return null;
        }
        try (InputStream in = appContext.getAssets().open(PROXY_ASSET_PATH)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            logWarn("Failed to read " + PROXY_ASSET_PATH + ": " + e.getMessage());
            return null;
        }
    }

    private int countConfiguredAndroidModels() {
        if (appContext == null) {
            return 0;
        }
        try {
            AiModelManager.ensureHealthLoaded(appContext);
            JSONObject cfg = AiModelManager.getConfig(appContext);
            return countActiveByokModelsFromConfig(cfg, AiProfileHealth.getInstance(), System.currentTimeMillis());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private boolean hasEnabledAndroidProfilesForAutoSync() {
        if (appContext == null) {
            return false;
        }
        try {
            AiModelManager.ensureHealthLoaded(appContext);
            JSONObject cfg = AiModelManager.getConfig(appContext);
            if (!cfg.optBoolean("enabled", false)) {
                return false;
            }
            return countActiveByokModelsFromConfig(cfg, AiProfileHealth.getInstance(), System.currentTimeMillis()) > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String buildCurrentStateJson(boolean ok, String overrideMessage) {
        RemoteDesktopManager.ByokPrefs prefs = RemoteDesktopManager.getByokPrefs(appContext);
        List<String> detectedIps = RemoteByokLanServer.detectReachableLanIps();
        int modelCount = countConfiguredAndroidModels();
        boolean hasProfiles = modelCount > 0;

        boolean curEnabled;
        boolean curActive;
        boolean curBusy = isBusy();
        String curActiveUrl;
        String curStatus;
        String curMessage;
        boolean curBoqBlocked;
        synchronized (stateLock) {
            curEnabled = enabled;
            curActive = active;
            curActiveUrl = active ? activeRedactedUrl : "";
            curStatus = status;
            curMessage = overrideMessage != null ? overrideMessage : message;
            curBoqBlocked = boqBlocked;
        }
        if (!ok && overrideMessage != null) {
            curStatus = "error";
        }
        return buildStateJson(
                ok,
                curEnabled,
                curActive,
                curBusy,
                prefs.mode,
                prefs.autoSync,
                prefs.lanHostOverride,
                detectedIps,
                curActiveUrl,
                modelCount,
                hasProfiles,
                curStatus,
                redactDiagnosticMessage(curMessage, lanServer.getActiveToken()),
                curBoqBlocked);
    }

    /**
     * Pure JSON state builder strictly matching the shared JS &lt;-&gt; Android bridge contract.
     * NEVER accepts or emits API keys, OAuth tokens, or raw LAN bridge path tokens.
     */
    static String buildStateJson(boolean ok,
                                 boolean enabled,
                                 boolean active,
                                 boolean busy,
                                 String mode,
                                 boolean autoSync,
                                 String lanHostOverride,
                                 List<String> detectedLanIps,
                                 String activeUrl,
                                 int modelCount,
                                 boolean hasAndroidProfiles,
                                 String status,
                                 String message,
                                 boolean boqBlocked) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("ok", ok);
            obj.put("enabled", enabled);
            obj.put("active", active);
            obj.put("busy", busy);
            obj.put("mode", RemoteDesktopManager.normalizeByokMode(mode));
            obj.put("autoSync", autoSync);
            obj.put("lanHostOverride", lanHostOverride != null ? lanHostOverride : "");
            JSONArray ipsArr = new JSONArray();
            if (detectedLanIps != null) {
                for (String ip : detectedLanIps) {
                    if (ip != null && !ip.isEmpty()) {
                        ipsArr.put(ip);
                    }
                }
            }
            obj.put("detectedLanIps", ipsArr);
            obj.put("activeUrl", activeUrl != null ? activeUrl : "");
            obj.put("modelCount", Math.max(0, modelCount));
            obj.put("hasAndroidProfiles", hasAndroidProfiles);
            obj.put("status", status != null && !status.isEmpty() ? status : "idle");
            obj.put("message", message != null ? message : "");
            obj.put("boqBlocked", boqBlocked);
            return obj.toString();
        } catch (Throwable e) {
            return "{\"ok\":false,\"enabled\":false,\"active\":false,\"busy\":false,"
                    + "\"mode\":\"loopback\",\"autoSync\":false,\"lanHostOverride\":\"\","
                    + "\"detectedLanIps\":[],\"activeUrl\":\"\",\"modelCount\":0,"
                    + "\"hasAndroidProfiles\":false,\"status\":\"error\","
                    + "\"message\":\"Failed to serialize BYOK state\",\"boqBlocked\":false}";
        }
    }

    /**
     * Counts active catalog BYOK models (including multi-effort variants, capped at 150) using
     * the exact same selection rules as {@link CloudCodeHybridProxy}.
     */
    static int countActiveByokModelsFromConfig(JSONObject cfg, AiProfileHealth health, long nowMs) {
        if (cfg == null) {
            return 0;
        }
        List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
        List<AiProfileStore.ProfileSpec> usable = new ArrayList<AiProfileStore.ProfileSpec>();
        for (AiProfileStore.ProfileSpec spec : allSpecs) {
            if (AiProfileStore.isUsableProfile(spec)) {
                usable.add(spec);
            }
        }
        if (usable.isEmpty()) {
            return 0;
        }

        boolean multiMode = cfg.optBoolean("multiProviderMode", false)
                || "multi".equals(cfg.optString("activeProvider", ""));
        String activeId = cfg.optString("activeProfileId", "");
        List<AiProfileStore.ProfileSpec> selected;
        if (!multiMode) {
            AiProfileStore.ProfileSpec picked = AiProfileStore.selectFirstHealthyProfile(
                    usable, activeId, health, nowMs);
            selected = picked != null
                    ? Collections.singletonList(picked)
                    : Collections.<AiProfileStore.ProfileSpec>emptyList();
        } else {
            selected = usable;
        }

        int maxByokSlots = AiProfileStore.BYOK_PLACEHOLDER_MAX - AiProfileStore.BYOK_PLACEHOLDER_START;
        Set<String> activeKeys = new LinkedHashSet<String>();
        for (AiProfileStore.ProfileSpec spec : selected) {
            if (spec == null || spec.rawJson == null) {
                continue;
            }
            String targetPid = !multiMode ? AiProfileStore.AUTO_PROFILE_ID : spec.id;
            JSONArray mArr = spec.rawJson.optJSONArray("models");
            if (mArr == null) {
                continue;
            }
            for (int i = 0; i < mArr.length(); i++) {
                if (activeKeys.size() >= maxByokSlots) {
                    break;
                }
                JSONObject m = mArr.optJSONObject(i);
                if (m == null || !m.optBoolean("enabled", true)) {
                    continue;
                }
                String rawId = m.optString("modelId", "").trim();
                if (rawId.isEmpty()) {
                    continue;
                }
                List<String> efforts = extractCanonicalEfforts(m);
                int remaining = maxByokSlots - activeKeys.size();
                if (efforts.size() >= 2 && efforts.size() <= remaining) {
                    for (String ef : efforts) {
                        activeKeys.add(AiProfileStore.makeByokModelKey(targetPid, rawId, ef));
                    }
                } else {
                    activeKeys.add(AiProfileStore.makeByokModelKey(targetPid, rawId));
                }
            }
        }
        return activeKeys.size();
    }

    private static List<String> extractCanonicalEfforts(JSONObject modelJson) {
        if (modelJson == null) {
            return Collections.emptyList();
        }
        JSONArray arr = modelJson.optJSONArray("supportedEfforts");
        if (arr == null || arr.length() == 0) {
            return Collections.emptyList();
        }
        List<String> raw = new ArrayList<String>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim();
            if (!s.isEmpty()) {
                raw.add(s);
            }
        }
        return AiProfileStore.canonicalizeEfforts(raw);
    }

    /** Detects whether a Desktop path uses Windows drive/UNC format vs POSIX. */
    static boolean isWindowsPath(String path) {
        if (path == null) {
            return false;
        }
        String p = path.trim();
        if (p.length() >= 3
                && ((p.charAt(0) >= 'A' && p.charAt(0) <= 'Z') || (p.charAt(0) >= 'a' && p.charAt(0) <= 'z'))
                && p.charAt(1) == ':'
                && (p.charAt(2) == '\\' || p.charAt(2) == '/')) {
            return true;
        }
        if (p.startsWith("\\\\")) {
            return true;
        }
        return p.indexOf('\\') >= 0 && !p.startsWith("/");
    }

    static String joinTargetDir(String standaloneDir, String subDir, boolean windows) {
        String base = standaloneDir != null ? standaloneDir.trim() : "";
        while (base.length() > 1 && (base.endsWith("/") || base.endsWith("\\"))) {
            if (windows && base.length() == 3 && base.charAt(1) == ':') {
                break;
            }
            base = base.substring(0, base.length() - 1);
        }
        if (windows) {
            String normBase = base.replace('/', '\\');
            if (normBase.endsWith("\\")) {
                return normBase + subDir;
            }
            return normBase + "\\" + subDir;
        }
        if ("/".equals(base)) {
            return "/" + subDir;
        }
        return base + "/" + subDir;
    }

    static String joinTargetPath(String standaloneDir, String subDir, String fileName, boolean windows) {
        String base = standaloneDir != null ? standaloneDir.trim() : "";
        while (base.length() > 1 && (base.endsWith("/") || base.endsWith("\\"))) {
            // Preserve root like "C:\" or "/"
            if (windows && base.length() == 3 && base.charAt(1) == ':') {
                break;
            }
            base = base.substring(0, base.length() - 1);
        }
        if (windows) {
            String normBase = base.replace('/', '\\');
            if (normBase.endsWith("\\")) {
                return normBase + subDir + "\\" + fileName;
            }
            return normBase + "\\" + subDir + "\\" + fileName;
        }
        if ("/".equals(base)) {
            return "/" + subDir + "/" + fileName;
        }
        return base + "/" + subDir + "/" + fileName;
    }

    /**
     * Converts a POSIX or Windows filesystem path into an RFC 3986 {@code file://} URI suitable
     * for {@code LanguageServerService/WriteFile}.
     */
    static String toFileUri(String fsPath, boolean windows) {
        if (fsPath == null || fsPath.trim().isEmpty()) {
            return "";
        }
        String p = fsPath.trim();
        if (windows) {
            if (p.startsWith("\\\\")) {
                // UNC path: \\server\share\dir\file -> file://server/share/dir/file
                String rest = p.substring(2).replace('\\', '/');
                int firstSlash = rest.indexOf('/');
                if (firstSlash <= 0) {
                    return "file://" + encodeUriPathSegments(rest, false);
                }
                String host = rest.substring(0, firstSlash);
                String pathPart = rest.substring(firstSlash);
                return "file://" + host + encodeUriPathSegments(pathPart, false);
            }
            String slashPath = p.replace('\\', '/');
            if (!slashPath.startsWith("/")) {
                slashPath = "/" + slashPath;
            }
            return "file://" + encodeUriPathSegments(slashPath, true);
        }
        String slashPath = p.startsWith("/") ? p : ("/" + p);
        return "file://" + encodeUriPathSegments(slashPath, false);
    }

    private static String encodeUriPathSegments(String slashPath, boolean preserveWindowsDriveColon) {
        String[] segments = slashPath.split("/", -1);
        StringBuilder sb = new StringBuilder(slashPath.length() + 16);
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            String seg = segments[i];
            if (preserveWindowsDriveColon && i == 1 && seg.length() == 2
                    && ((seg.charAt(0) >= 'A' && seg.charAt(0) <= 'Z')
                    || (seg.charAt(0) >= 'a' && seg.charAt(0) <= 'z'))
                    && seg.charAt(1) == ':') {
                sb.append(seg);
                continue;
            }
            byte[] utf8 = seg.getBytes(StandardCharsets.UTF_8);
            for (byte b : utf8) {
                int c = b & 0xFF;
                boolean unreserved = (c >= 'A' && c <= 'Z')
                        || (c >= 'a' && c <= 'z')
                        || (c >= '0' && c <= '9')
                        || c == '-' || c == '.' || c == '_' || c == '~';
                if (unreserved) {
                    sb.append((char) c);
                } else {
                    sb.append(String.format(Locale.US, "%%%02X", c));
                }
            }
        }
        return sb.toString();
    }

    static boolean containsControlOrQuoteInjection(String path) {
        return containsUnsafePathChars(path, false);
    }

    /**
     * Rejects control chars / double quotes on all OSes, and additionally rejects shell
     * metacharacters that can break out of {@code cmd.exe}/{@code icacls} or iCloud/PowerShell
     * quoting when the path is embedded in a terminal command.
     *
     * <p>{@code !} is rejected on POSIX too: it is not safely expressible inside the double-quoted
     * argument list of the {@code sh -c} launcher when the outer shell runs with
     * {@code histexpand} enabled, so a path containing it is refused rather than mis-quoted.
     */
    static boolean containsUnsafePathChars(String path, boolean windows) {
        if (path == null) {
            return true;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '"') {
                return true;
            }
            if (windows && (c == '$' || c == '`' || c == '%' || c == '!')) {
                return true;
            }
            if (c == '&' || c == '|' || c == '<' || c == '>' || c == '^'
                    || c == ';' || c == '(' || c == ')' || c == '\'') {
                return true;
            }
            if (!windows && c == '!') {
                return true;
            }
        }
        return false;
    }

    /**
     * Generates the small cross-OS Node.js launcher written to
     * {@code <standaloneDir>/agy-remote-byok/launcher.mjs} via {@code WriteFile}.
     * Enforces {@code 0600} / {@code icacls :(F)} user-only permissions on {@code config.json}
     * (including NTFS DELETE permission required for atomic {@code renameSync} updates),
     * verifies Node &gt;= 18, reuses/live-reloads an existing healthy proxy on {@code 127.0.0.1:45169}
     * without respawning, or spawns {@code proxy.mjs} detached and waits for {@code /health}.
     */
    static String buildLauncherScript(int port, String runNonce) {
        String safeNonce = runNonce != null ? runNonce : "0000";
        return "import crypto from 'node:crypto';\n"
                + "import fs from 'node:fs';\n"
                + "import http from 'node:http';\n"
                + "import path from 'node:path';\n"
                + "import { execFileSync, spawn } from 'node:child_process';\n"
                + "import { fileURLToPath } from 'node:url';\n"
                + "const PORT = " + port + ";\n"
                + "const nonceIdx = process.argv.indexOf('--nonce');\n"
                + "const NONCE = (nonceIdx >= 0 && process.argv[nonceIdx + 1]) ? process.argv[nonceIdx + 1] : " + JSONObject.quote(safeNonce) + ";\n"
                + "const READY_PREFIX = ['__AGY_BYOK', 'READY__'].join('_') + ':' + NONCE + ':';\n"
                + "const ERR_PREFIX = ['__AGY_BYOK', 'ERR__'].join('_') + ':' + NONCE + ':';\n"
                + "const dir = path.dirname(fileURLToPath(import.meta.url));\n"
                + "const proxyPath = path.join(dir, 'proxy.mjs');\n"
                + "const configPath = path.join(dir, 'config.json');\n"
                + "const pidPath = path.join(dir, 'proxy.pid');\n"
                + "// Locks an NTFS path to the current user only, via a direct argv (never cmd /c) so a\n"
                + "// principal containing spaces or metacharacters cannot be reinterpreted by a shell.\n"
                + "function lockAcl(target, specs) {\n"
                + "  const user = process.env.USERNAME || '';\n"
                + "  const domain = process.env.USERDOMAIN || '';\n"
                + "  const principal = domain && user ? (domain + '\\\\' + user) : user;\n"
                + "  if (!principal) return;\n"
                + "  try {\n"
                + "    execFileSync('icacls', [target, '/inheritance:r', '/grant:r', ...specs], { stdio: 'ignore', windowsHide: true });\n"
                + "  } catch {}\n"
                + "}\n"
                + "const major = Number.parseInt(String(process.versions.node || '').split('.')[0], 10);\n"
                + "if (!Number.isFinite(major) || major < 18) {\n"
                + "  console.log(ERR_PREFIX + 'NODE_OLD:' + process.versions.node);\n"
                + "  process.exit(1);\n"
                + "}\n"
                + "try {\n"
                + "  if (process.platform === 'win32') {\n"
                + "    const user = process.env.USERNAME || '';\n"
                + "    const domain = process.env.USERDOMAIN || '';\n"
                + "    const principal = domain && user ? (domain + '\\\\' + user) : user;\n"
                + "    if (principal) {\n"
                + "      lockAcl(dir, [principal + ':(OI)(CI)(F)']);\n"
                + "      if (fs.existsSync(configPath)) {\n"
                + "        lockAcl(configPath, [principal + ':(F)']);\n"
                + "      }\n"
                + "    }\n"
                + "  } else {\n"
                + "    fs.chmodSync(dir, 0o700);\n"
                + "    if (fs.existsSync(configPath)) {\n"
                + "      fs.chmodSync(configPath, 0o600);\n"
                + "    }\n"
                + "  }\n"
                + "} catch {}\n"
                + "if (process.argv.includes('--init-only')) {\n"
                + "  console.log(READY_PREFIX + JSON.stringify({ modelCount: 0, initOnly: true }));\n"
                + "  process.exit(0);\n"
                + "}\n"
                + "function checkHealth() {\n"
                + "  return new Promise((resolve) => {\n"
                + "    const req = http.get({ host: '127.0.0.1', port: PORT, path: '/health', timeout: 1200 }, (res) => {\n"
                + "      const chunks = [];\n"
                + "      res.on('data', (c) => chunks.push(c));\n"
                + "      res.on('end', () => {\n"
                + "        if (res.statusCode !== 200) return resolve(null);\n"
                + "        try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8'))); } catch { resolve(null); }\n"
                + "      });\n"
                + "    });\n"
                + "    req.on('error', () => resolve(null));\n"
                + "    req.on('timeout', () => { req.destroy(); resolve(null); });\n"
                + "  });\n"
                + "}\n"
                + "async function main() {\n"
                + "  const cfgRaw = fs.existsSync(configPath) ? fs.readFileSync(configPath) : Buffer.alloc(0);\n"
                + "  const expectedHash = crypto.createHash('sha256').update(cfgRaw).digest('hex');\n"
                + "  const existing = await checkHealth();\n"
                + "  if (existing && existing.ok === true && existing.service === 'agy-remote-byok-proxy') {\n"
                + "    if (path.resolve(String(existing.configPath || '')) === path.resolve(configPath) && existing.configHash === expectedHash) {\n"
                + "      console.log(READY_PREFIX + JSON.stringify({ modelCount: existing.modelCount || 0, reused: true }));\n"
                + "      return;\n"
                + "    }\n"
                + "    if (Number.isInteger(existing.pid) && existing.pid > 0) {\n"
                + "      // `existing` comes from an unauthenticated loopback HTTP response; only trust the\n"
                + "      // pid when it matches the one this launcher wrote to proxy.pid.\n"
                + "      let pidFromFile = 0;\n"
                + "      try {\n"
                + "        const rawPid = String(fs.readFileSync(pidPath, 'utf8')).trim();\n"
                + "        if (/^\\d+$/.test(rawPid)) pidFromFile = Number.parseInt(rawPid, 10);\n"
                + "      } catch { pidFromFile = 0; }\n"
                + "      const safePid = Number.isInteger(pidFromFile) && pidFromFile > 0 && pidFromFile === existing.pid && existing.pid !== process.pid;\n"
                + "      if (safePid) {\n"
                + "        try { process.kill(existing.pid, 'SIGTERM'); } catch {}\n"
                + "        for (let i = 0; i < 15; i++) {\n"
                + "          await new Promise((r) => setTimeout(r, 150));\n"
                + "          if (!(await checkHealth())) break;\n"
                + "        }\n"
                + "      }\n"
                + "    }\n"
                + "  } else if (existing) {\n"
                + "    console.log(ERR_PREFIX + 'PORT_IN_USE:' + PORT);\n"
                + "    process.exit(1);\n"
                + "  }\n"
                + "  const child = spawn(process.execPath, [proxyPath, '--port', String(PORT), '--host', '127.0.0.1', '--config', configPath, '--pid-file', pidPath], {\n"
                + "    detached: true,\n"
                + "    stdio: 'ignore',\n"
                + "    windowsHide: true,\n"
                + "  });\n"
                + "  child.unref();\n"
                + "  const deadline = Date.now() + 8000;\n"
                + "  while (Date.now() < deadline) {\n"
                + "    await new Promise((r) => setTimeout(r, 150));\n"
                + "    const h = await checkHealth();\n"
                + "    if (h && h.ok === true && h.service === 'agy-remote-byok-proxy') {\n"
                + "      console.log(READY_PREFIX + JSON.stringify({ modelCount: h.modelCount || 0, reused: false }));\n"
                + "      return;\n"
                + "    }\n"
                + "  }\n"
                + "  console.log(ERR_PREFIX + 'START_TIMEOUT:' + PORT);\n"
                + "  process.exit(1);\n"
                + "}\n"
                + "main().catch((e) => {\n"
                + "  console.log(ERR_PREFIX + 'LAUNCHER_ERR:' + String(e && e.message ? e.message : e));\n"
                + "  process.exit(1);\n"
                + "});\n";
    }

    /**
     * Builds the cross-OS directory-hardening pre-flight command run BEFORE {@code config.json}
     * is pushed via {@code WriteFile}, locking {@code agy-remote-byok} ({@code 0700} / NTFS
     * user-only inherited DACL) and verifying Node &gt;= 18 upfront.
     */
    static String buildTerminalInitCommand(String dirFsPath,
                                           String launcherFsPath,
                                           boolean windows,
                                           String runNonce) {
        String safeNonce = runNonce != null ? runNonce : "0000";
        if (windows) {
            return "cmd /c icacls \"" + dirFsPath + "\" /inheritance:r /grant:r \"%USERNAME%:(OI)(CI)(F)\"\r\n"
                    + "node \"" + launcherFsPath + "\" --init-only --nonce " + safeNonce + "\r\n"
                    + "cmd /c echo __AGY_BYOK_^END_" + safeNonce + "\r\n";
        }
        return "sh -c 'chmod 700 \"$1\" 2>/dev/null; PATH=\"$PATH:/opt/homebrew/bin:/usr/local/bin\"; "
                + "if command -v node >/dev/null 2>&1; then node \"$2\" --init-only --nonce " + safeNonce + "; "
                + "else printf \"%s%s\\n\" \"__AGY_BYOK_\" \"ERR__:" + safeNonce + ":NODE_MISSING\"; fi' "
                + "_ " + quotePosixSingle(dirFsPath) + " " + quotePosixSingle(launcherFsPath) + "\n";
    }

    /**
     * Builds the cross-OS single-line command sent via {@code SendTerminalInput}.
     * Splits sentinel tokens in the command text so PTY echo never triggers false-positive matches.
     */
    static String buildTerminalLaunchCommand(String configFsPath,
                                             String launcherFsPath,
                                             boolean windows,
                                             String runNonce) {
        String safeNonce = runNonce != null ? runNonce : "0000";
        if (windows) {
            // Works identically in cmd.exe, Windows PowerShell 5.1, and pwsh 7.
            // cmd /c echo __AGY_BYOK_^END_<nonce> strips '^' only when executed so ConPTY
            // 80-col line wrapping of the echoed input can NEVER trigger winEnd prematurely.
            // cmd /c is required for %USERNAME% expansion; the principal:perms spec is quoted as a
            // single argument so usernames containing spaces still parse.
            return "cmd /c icacls \"" + configFsPath + "\" /inheritance:r /grant:r \"%USERNAME%:F\"\r\n"
                    + "node \"" + launcherFsPath + "\"\r\n"
                    + "cmd /c echo __AGY_BYOK_^END_" + safeNonce + "\r\n";
        }
        return "sh -c 'chmod 600 \"$1\" 2>/dev/null; PATH=\"$PATH:/opt/homebrew/bin:/usr/local/bin\"; "
                + "if command -v node >/dev/null 2>&1; then node \"$2\"; "
                + "else printf \"%s%s\\n\" \"__AGY_BYOK_\" \"ERR__:" + safeNonce + ":NODE_MISSING\"; fi' "
                + "_ " + quotePosixSingle(configFsPath) + " " + quotePosixSingle(launcherFsPath) + "\n";
    }

    /** POSIX single-quoting prevents all shell/histexpand (`!`, `$`, backticks, `\`) interpretation. */
    private static String quotePosixSingle(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }

    /** Parses terminal output for our nonce-scoped READY / ERR sentinels (immune to PTY echo). */
    static TerminalLaunchOutcome parseTerminalLaunchOutcome(String output, String runNonce) {
        if (output == null || output.isEmpty() || runNonce == null || runNonce.isEmpty()) {
            return null;
        }
        String clean = stripAnsiSequences(output);
        String readyMarker = "__AGY_BYOK_READY__:" + runNonce + ":";
        int readyIdx = clean.indexOf(readyMarker);
        if (readyIdx >= 0) {
            String after = clean.substring(readyIdx + readyMarker.length());
            int nl = findLineEnd(after);
            String jsonPart = (nl >= 0 ? after.substring(0, nl) : after).trim();
            // Wait for newline or closing brace so chunked JSON is complete
            if (nl >= 0 || jsonPart.endsWith("}")) {
                int modelCount = 0;
                try {
                    JSONObject obj = new JSONObject(jsonPart);
                    modelCount = obj.optInt("modelCount", 0);
                } catch (Throwable ignored) {
                }
                return new TerminalLaunchOutcome(true, false, "READY", "", modelCount);
            }
            return null;
        }

        String errMarker = "__AGY_BYOK_ERR__:" + runNonce + ":";
        int errIdx = clean.indexOf(errMarker);
        if (errIdx >= 0) {
            String after = clean.substring(errIdx + errMarker.length());
            int nl = findLineEnd(after);
            if (nl < 0) {
                return null;
            }
            String line = after.substring(0, nl).trim();
            int colon = line.indexOf(':');
            String code = colon >= 0 ? line.substring(0, colon) : line;
            String detail = colon >= 0 ? line.substring(colon + 1) : "";
            return new TerminalLaunchOutcome(false, true, code, detail, 0);
        }

        // Windows fallback sentinel: standalone line "__AGY_BYOK_END_<nonce>" (not preceded by "echo ")
        String winEnd = "__AGY_BYOK_END_" + runNonce;
        String[] lines = clean.split("\\r?\\n");
        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (winEnd.equals(trimmed)) {
                String lower = clean.toLowerCase(Locale.US);
                if (lower.contains("not recognized") || lower.contains("commandnotfound")) {
                    return new TerminalLaunchOutcome(false, true, "NODE_MISSING", "", 0);
                }
                return new TerminalLaunchOutcome(false, true, "LAUNCHER_EXITED",
                        "Desktop launcher exited without reporting proxy readiness.", 0);
            }
        }
        return null;
    }

    private static String formatTerminalLaunchError(TerminalLaunchOutcome o) {
        if (o == null) {
            return "Failed to start Desktop loopback proxy.";
        }
        if ("NODE_MISSING".equals(o.code)) {
            return "Node.js (>= 18) is not installed on Desktop. Install Node.js 18+ or switch to Direct LAN / Tailscale mode.";
        }
        if ("NODE_OLD".equals(o.code)) {
            return "Desktop Node.js v" + o.detail
                    + " is too old (Node.js >= 18 required). Upgrade Node.js or switch to Direct LAN / Tailscale mode.";
        }
        if ("PORT_IN_USE".equals(o.code)) {
            return "Desktop port 127.0.0.1:" + DESKTOP_LOOPBACK_PORT
                    + " is already in use by another process. Stop it or switch to Direct LAN mode.";
        }
        if (o.detail != null && !o.detail.isEmpty()) {
            return o.detail;
        }
        return "Failed to start Desktop loopback proxy (" + o.code + ").";
    }

    private static int findLineEnd(String s) {
        int r = s.indexOf('\r');
        int n = s.indexOf('\n');
        if (r < 0) return n;
        if (n < 0) return r;
        return Math.min(r, n);
    }

    private static String stripAnsiSequences(String s) {
        if (s == null || s.indexOf('\u001b') < 0) {
            return s != null ? s : "";
        }
        String noOsc = s.replaceAll("\\u001b\\][^\\u0007\\u001b]*(?:\\u0007|\\u001b\\\\)", "");
        return noOsc.replaceAll("\\u001b\\[[0-9;?]*[ -/]*[@-~]", "");
    }

    /** Encodes a JSON payload into a 5-byte ConnectRPC server-streaming request frame. */
    static byte[] encodeConnectJsonFrame(byte[] jsonBytes) {
        byte[] payload = jsonBytes != null ? jsonBytes : new byte[0];
        int len = payload.length;
        byte[] framed = new byte[5 + len];
        framed[0] = 0x00;
        framed[1] = (byte) ((len >>> 24) & 0xFF);
        framed[2] = (byte) ((len >>> 16) & 0xFF);
        framed[3] = (byte) ((len >>> 8) & 0xFF);
        framed[4] = (byte) (len & 0xFF);
        System.arraycopy(payload, 0, framed, 5, len);
        return framed;
    }

    /** Represents one decoded 5-byte ConnectRPC server-streaming frame. */
    static final class ConnectFrame {
        final int flags;
        final String json;

        ConnectFrame(int flags, String json) {
            this.flags = flags;
            this.json = json != null ? json : "";
        }

        boolean isEndStream() {
            return (flags & 0x02) != 0;
        }
    }

    /** Incrementally decodes 5-byte ConnectRPC streaming envelopes (with raw JSON fallback). */
    static final class ConnectFrameAccumulator {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        synchronized List<String> feed(byte[] chunk) {
            List<ConnectFrame> frames = feedFrames(chunk);
            List<String> out = new ArrayList<String>(frames.size());
            for (ConnectFrame f : frames) {
                if (!f.isEndStream() && !f.json.isEmpty()) {
                    out.add(f.json);
                }
            }
            return out;
        }

        synchronized List<ConnectFrame> feedFrames(byte[] chunk) {
            List<ConnectFrame> out = new ArrayList<ConnectFrame>();
            if (chunk == null || chunk.length == 0) {
                return out;
            }
            buf.write(chunk, 0, chunk.length);
            byte[] data = buf.toByteArray();

            // Defensive fallback if relay delivers unframed raw JSON objects
            if (data.length > 0 && data[0] == '{') {
                String txt = new String(data, StandardCharsets.UTF_8).trim();
                if (txt.endsWith("}")) {
                    buf.reset();
                    out.add(new ConnectFrame(0x00, txt));
                }
                return out;
            }

            int pos = 0;
            while (pos + 5 <= data.length) {
                int flags = data[pos] & 0xFF;
                int frameLen = ((data[pos + 1] & 0xFF) << 24)
                        | ((data[pos + 2] & 0xFF) << 16)
                        | ((data[pos + 3] & 0xFF) << 8)
                        | (data[pos + 4] & 0xFF);
                if (frameLen < 0 || frameLen > 4 * 1024 * 1024) {
                    // Corrupted framing; reset
                    buf.reset();
                    return out;
                }
                if (pos + 5 + frameLen > data.length) {
                    break;
                }
                String payloadStr = frameLen > 0
                        ? new String(data, pos + 5, frameLen, StandardCharsets.UTF_8) : "";
                // Emit BOTH data frames (0x00) AND EndStreamResponse frames (0x02) so errors surface immediately
                out.add(new ConnectFrame(flags, payloadStr));
                pos += 5 + frameLen;
            }
            if (pos > 0) {
                buf.reset();
                if (pos < data.length) {
                    buf.write(data, pos, data.length - pos);
                }
            }
            return out;
        }
    }

    /** Inspects relay stream chunk headers for embedded non-2xx upstream HTTP errors. */
    static TerminalLaunchOutcome parseStreamHeaderErrorOutcome(Map<String, String> headers, byte[] payload) {
        String upstreamErrStatus = RelayCodec.extractUpstreamErrorStatus(headers);
        if (upstreamErrStatus == null) {
            return null;
        }
        int statusCode = 500;
        try {
            statusCode = Integer.parseInt(upstreamErrStatus);
        } catch (NumberFormatException ignored) {
        }
        int canonical = RelayCodec.mapHttpStatusToCanonical(statusCode);
        String msg = "HTTP " + statusCode;
        if (payload != null && payload.length > 0) {
            String raw = new String(payload, StandardCharsets.UTF_8).trim();
            if (!raw.isEmpty()) {
                try {
                    JSONObject obj = new JSONObject(raw);
                    String c = obj.optString("code", "");
                    int cc = RelayCodec.mapConnectCodeToCanonical(c);
                    if (cc > 0) {
                        canonical = cc;
                    }
                    String m = obj.optString("message", "").trim();
                    if (!m.isEmpty()) {
                        msg = m;
                    }
                } catch (Throwable ignored) {
                    msg = raw.length() > 200 ? raw.substring(0, 200) : raw;
                }
            }
        }
        boolean blocked = isBoqBlockedResult(RemoteRelayClient.UnaryResult.error(statusCode, canonical, msg));
        return new TerminalLaunchOutcome(false, true, "STREAM_ERROR",
                "Terminal output stream error (" + statusCode + "): " + redactDiagnosticMessage(msg, ""),
                0, blocked);
    }

    /** Inspects a ConnectRPC {@code EndStreamResponse} ({@code flags & 0x02}) JSON frame for errors. */
    static TerminalLaunchOutcome parseEndStreamErrorOutcome(String endStreamJson) {
        if (endStreamJson == null || endStreamJson.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(endStreamJson);
            JSONObject err = obj.optJSONObject("error");
            if (err == null) {
                return null;
            }
            String codeStr = err.optString("code", "").trim();
            String msg = err.optString("message", "").trim();
            int canonical = RelayCodec.mapConnectCodeToCanonical(codeStr);
            int httpStatus = 500;
            if (canonical == 7) httpStatus = 403;
            else if (canonical == 5) httpStatus = 404;
            else if (canonical == 12) httpStatus = 501;
            else if (canonical == 16) httpStatus = 401;
            else if (canonical == 14) httpStatus = 503;
            String detailText = !msg.isEmpty() ? msg : (!codeStr.isEmpty() ? codeStr : "Stream error");
            boolean blocked = isBoqBlockedResult(
                    RemoteRelayClient.UnaryResult.error(httpStatus, canonical, detailText));
            return new TerminalLaunchOutcome(false, true, "STREAM_ERROR",
                    "Terminal output stream error: " + redactDiagnosticMessage(detailText, ""),
                    0, blocked);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String extractTerminalOutputText(String frameJson) {
        if (frameJson == null || frameJson.trim().isEmpty()) {
            return "";
        }
        try {
            JSONObject obj = new JSONObject(frameJson);
            String b64 = obj.optString("output", "");
            if (b64.isEmpty()) {
                return "";
            }
            byte[] decoded = RelayCodec.base64Decode(b64);
            return decoded.length > 0 ? new String(decoded, StandardCharsets.UTF_8) : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String parseStandaloneDir(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return "";
        }
        try {
            JSONObject obj = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            String dir = obj.optString("standaloneDir", "").trim();
            if (dir.isEmpty()) {
                dir = obj.optString("standalone_dir", "").trim();
            }
            return dir;
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String parseTerminalId(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return "";
        }
        try {
            JSONObject obj = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            JSONObject term = obj.optJSONObject("terminal");
            if (term != null) {
                String tid = term.optString("terminalId", "").trim();
                if (tid.isEmpty()) {
                    tid = term.optString("terminal_id", "").trim();
                }
                if (!tid.isEmpty()) {
                    return tid;
                }
            }
            String top = obj.optString("terminalId", "").trim();
            if (top.isEmpty()) {
                top = obj.optString("terminal_id", "").trim();
            }
            return top;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Identifies whether a failed {@code SetCloudCodeURL} (or relay) RPC was rejected by Google's
     * Boq Remote Control Relay ({@code 403}/{@code 404}/{@code 501}/{@code PERMISSION_DENIED}/
     * {@code UNIMPLEMENTED}) rather than Desktop's enterprise gateway or transient offline error.
     */
    static boolean isBoqBlockedResult(RemoteRelayClient.UnaryResult res) {
        if (res == null || res.ok) {
            return false;
        }
        String errLower = res.errorText != null ? res.errorText.toLowerCase(Locale.US) : "";
        if (errLower.contains("enterprise gateway")) {
            return false;
        }
        if (res.status == 403 || res.status == 404 || res.status == 501) {
            return true;
        }
        if (res.canonicalCode == 7 || res.canonicalCode == 12 || res.canonicalCode == 5) {
            return true;
        }
        return errLower.contains("permission_denied")
                || errLower.contains("unimplemented")
                || errLower.contains("method not allowed");
    }

    static String redactDiagnosticMessage(String raw, String activeLanToken) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String out = raw;
        if (activeLanToken != null && !activeLanToken.isEmpty() && out.contains(activeLanToken)) {
            out = out.replace(activeLanToken, "<token>");
        }
        out = BEARER_REDACT_RE.matcher(out).replaceAll("$1[REDACTED]");
        out = KEY_PREFIX_REDACT_RE.matcher(out).replaceAll("[REDACTED]");
        return out;
    }

    private static Map<String, String> buildUnaryJsonHeaders() {
        Map<String, String> hdrs = new HashMap<String, String>();
        hdrs.put("content-type", "application/json");
        hdrs.put("connect-protocol-version", "1");
        return hdrs;
    }

    private static String generateHexNonce(int byteCount) {
        byte[] bytes = new byte[byteCount];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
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
}
