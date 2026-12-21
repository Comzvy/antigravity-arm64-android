package com.agy.bridge;

import android.content.Context;
import android.webkit.JavascriptInterface;

import com.agy.runtime.RuntimeManager;
import com.agy.shell.ShizukuBridge;
import com.agy.theme.ThemeManager;
import com.agy.ui.MainActivity;

import java.lang.ref.WeakReference;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Minimal, low-privilege JavaScript bridge for the app UI. It is visible to
 * embedded frames, so shell, notification, and arbitrary URL capabilities must
 * not be exposed here. Native-only getters below are intentionally unannotated.
 */
public final class AndroidBridge {

    public static final int MAX_CLIPBOARD_CHARS = 256_000;

    /** Package-private hook allowing pure-JVM clipboard bounds/plain-text unit tests. */
    interface ClipboardOps {
        boolean writePlainText(String text);
        CharSequence readPlainText();
    }

    private final Context appContext;
    private final UiBridge ui = new UiBridge();
    private final ThemeBridge themeBridge;
    private final EngineBridge engine;
    private final EngineConfigJson config;
    private final String blobBridgeToken = createBlobBridgeToken();
    private final ClipboardOps clipboardOps;
    private volatile android.os.Handler mainHandler;
    private volatile WeakReference<MainActivity> activityRef;
    private volatile boolean terminalContextActive = false;
    private final com.agy.update.AppUpdateManager.StateListener appUpdateListener =
            new com.agy.update.AppUpdateManager.StateListener() {
                @Override
                public void onStateChanged(String stateJson) {
                    String safeJson = escapeJsonForEvaluateJavascript(stateJson);
                    dispatchLocalLlmJs(
                            "window.__onAgAppUpdateState && window.__onAgAppUpdateState(" + safeJson + ");");
                }
            };

    public AndroidBridge(Context context, RuntimeManager runtime,
                         ShizukuBridge shizuku, ThemeManager theme) {
        this.appContext = context.getApplicationContext();
        this.themeBridge = new ThemeBridge(theme);
        this.engine = new EngineBridge(runtime);
        this.config = new EngineConfigJson(appContext, runtime, engine, shizuku, themeBridge);
        this.clipboardOps = null;
    }

    /** Package-private constructor for pure-JVM token-gate unit tests without Android stubs. */
    AndroidBridge(ThemeBridge themeBridge) {
        this(themeBridge, null);
    }

    /** Package-private constructor for pure-JVM clipboard unit tests without Android stubs. */
    AndroidBridge(ThemeBridge themeBridge, ClipboardOps clipboardOps) {
        this.appContext = null;
        this.themeBridge = themeBridge;
        this.engine = null;
        this.config = null;
        this.clipboardOps = clipboardOps;
    }

    private android.os.Handler getMainHandler() {
        android.os.Handler h = mainHandler;
        if (h == null) {
            android.os.Looper mainLooper = android.os.Looper.getMainLooper();
            if (mainLooper != null) {
                h = new android.os.Handler(mainLooper);
                mainHandler = h;
            }
        }
        return h;
    }

    static String clampClipboardText(CharSequence cs) {
        if (cs == null || cs.length() == 0) {
            return "";
        }
        if (cs.length() > MAX_CLIPBOARD_CHARS) {
            return cs.subSequence(0, MAX_CLIPBOARD_CHARS).toString();
        }
        return cs.toString();
    }

    /** Host activity, used to dismiss the native splash once the UI has painted. */
    public void setActivity(MainActivity activity) {
        this.activityRef = activity != null ? new WeakReference<MainActivity>(activity) : null;
        ui.setActivity(activity);
        if (activity != null) {
            com.agy.update.AppUpdateManager.addStateListener(appUpdateListener);
        } else {
            com.agy.update.AppUpdateManager.removeStateListener(appUpdateListener);
        }
    }

    @JavascriptInterface
    public void onUiReady(String token) {
        if (matchesNativeBridgeToken(token)) {
            ui.onUiReady();
        }
    }

    @JavascriptInterface
    public void openDirectoryPicker(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    act.launchDirectoryPicker();
                }
            });
        }
    }

    /** Launches the built-in native Android AgentBrowserActivity viewer (token-gated, no arbitrary URL arg). */
    @JavascriptInterface
    public boolean openAgentBrowser(String token) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return false;
        }
        try {
            final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
            final Context ctx = act != null ? act : appContext;
            final android.content.Intent intent = new android.content.Intent(
                    ctx, com.agy.browser.AgentBrowserActivity.class);
            if (act != null) {
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            act.startActivity(intent);
                        } catch (Exception ignored) {
                        }
                    }
                });
            } else {
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                appContext.startActivity(intent);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Opens a local file (e.g. .apk installer or any file with a supporting Android app). */
    @JavascriptInterface
    public boolean openLocalFile(String token, String fileUriOrPath) {
        if (!matchesNativeBridgeToken(token) || fileUriOrPath == null || fileUriOrPath.trim().isEmpty()) {
            return false;
        }
        String raw = fileUriOrPath.trim();
        String path;
        if (raw.startsWith("file://")) {
            path = android.net.Uri.parse(raw).getPath();
        } else if (raw.startsWith("/")) {
            path = raw;
        } else {
            return false;
        }
        if (path == null || path.isEmpty()) {
            return false;
        }
        try {
            final java.io.File target = new java.io.File(path).getCanonicalFile();
            if (!target.isFile() || !target.canRead()) {
                return false;
            }
            java.io.File appDataDir = appContext.getApplicationInfo() != null
                    && appContext.getApplicationInfo().dataDir != null
                    ? new java.io.File(appContext.getApplicationInfo().dataDir) : null;
            if (com.agy.util.AppFileProvider.isSensitivePath(
                    target.getCanonicalPath(), appContext.getFilesDir(), appDataDir)) {
                return false;
            }
            java.io.File[] allowedRoots = new java.io.File[] {
                appContext.getFilesDir(),
                appContext.getCacheDir(),
                android.os.Environment.getExternalStorageDirectory(),
                appContext.getExternalFilesDir(null),
                appContext.getExternalCacheDir()
            };
            boolean insideAllowed = false;
            for (java.io.File root : allowedRoots) {
                if (root != null && com.agy.util.PathSafety.isInside(root.getCanonicalFile(), target)) {
                    insideAllowed = true;
                    break;
                }
            }
            if (!insideAllowed) {
                return false;
            }
            final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
            final Context ctx = act != null ? act : appContext;
            if (act != null) {
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        com.agy.util.UriDispatcher.openFile(ctx, target);
                    }
                });
            } else {
                com.agy.util.UriDispatcher.openFile(ctx, target);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public void onUiError(String token, final String errorMessage) {
        if (matchesNativeBridgeToken(token)) {
            ui.onUiError(errorMessage);
        }
    }

    @JavascriptInterface
    public boolean setTheme(String token, String mode) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return themeBridge.setTheme(mode);
    }

    @JavascriptInterface
    public boolean setThemeByUser(String token, String mode) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return themeBridge.setThemeByUser(mode);
    }

    @JavascriptInterface
    public void onVisualThemeChanged(String token, String visual) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        themeBridge.onVisualThemeChanged(visual);
    }

    @JavascriptInterface
    public String getTheme() {
        return themeBridge.getTheme();
    }

    /** Raw OS theme; backs the WebView prefers-color-scheme shim. */
    @JavascriptInterface
    public String getSystemTheme() {
        return themeBridge.getSystemTheme();
    }

    @JavascriptInterface
    public boolean isDesktopMode() {
        return ui.isDesktopMode();
    }

    @JavascriptInterface
    public void setDesktopMode(String token, boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        ui.setDesktopMode(enabled);
    }

    /** Returns true when a Google OAuth session is active and BYOK coexists via CloudCodeHybridProxy. */
    @JavascriptInterface
    public boolean isHybridAiMode(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.oauth.OAuthTokenStore.hasToken(appContext);
    }

    /** Disconnects active Google login and restarts the core in No-Login BYOK Gateway mode. */
    @JavascriptInterface
    public boolean enterLocalByokMode(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.oauth.GoogleAccountManager.enterLocalByokMode(appContext);
    }

    /** Returns the user's AI Provider, API Key, and Model configuration JSON. */
    @JavascriptInterface
    public String getAiConfig(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{}";
        }
        return com.agy.ai.AiModelManager.getConfigJson(appContext);
    }

    /**
     * Saves the user's AI configuration, writes ~/.antigravity/settings.json, and either
     * refreshes the hybrid CloudCode catalog in place or restarts the core engine in pure BYOK mode.
     */
    @JavascriptInterface
    public boolean saveAiConfig(String token, String jsonConfig) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        boolean saved = com.agy.ai.AiModelManager.saveConfigJson(appContext, jsonConfig);
        if (saved) {
            if (!com.agy.oauth.OAuthTokenStore.hasToken(appContext)
                    && com.agy.oauth.GoogleAccountManager.isPendingAddAccount(appContext)) {
                com.agy.oauth.GoogleAccountManager.clearPendingAddAccount(appContext);
            }
            if (com.agy.ai.AiModelManager.isHybridModeActive(appContext)
                    && com.agy.core.CoreRuntimeState.serverUrl != null) {
                com.agy.ai.CloudCodeHybridProxy.TransitionResult res =
                        com.agy.ai.CloudCodeHybridProxy.invalidateCoreCaches(appContext);
                if (com.agy.ai.CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(appContext, res)) {
                    com.agy.core.CoreServerService.restartCore(appContext);
                }
            } else {
                com.agy.core.CoreServerService.restartCore(appContext);
            }
        }
        return saved;
    }

    /** Live-tests an API Key and fetches available models from the provider's endpoint. */
    @JavascriptInterface
    public String fetchAiModels(String token, String providerId, String baseUrl,
                                String apiKey, String wireProtocol) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.ai.AiModelManager.fetchModelsFromProvider(
                providerId, baseUrl, apiKey, wireProtocol);
    }

    /** Live-tests a specific profile synchronously and updates profile health without wiping exhaustion. */
    @JavascriptInterface
    public String testAiProfile(String token, String profileId, String providerId,
                                String baseUrl, String apiKey, String wireProtocol) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.ai.AiModelManager.testProfileAndFetchModels(
                appContext, profileId, providerId, baseUrl, apiKey, wireProtocol);
    }

    /** Tests a profile on a background thread and posts {@code window.__onAgAiProfileTestResult(requestId, result)}. */
    @JavascriptInterface
    public void testAiProfileAsync(String token, final String requestId, final String profileId,
                                   final String providerId, final String baseUrl,
                                   final String apiKey, final String wireProtocol) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final String resJson = com.agy.ai.AiModelManager.testProfileAndFetchModels(
                        appContext, profileId, providerId, baseUrl, apiKey, wireProtocol);
                final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
                if (act == null) {
                    return;
                }
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        android.webkit.WebView wv = act.getWebView();
                        if (wv == null) {
                            return;
                        }
                        try {
                            String safeJson = (resJson != null && !resJson.trim().isEmpty())
                                    ? resJson
                                    : "{\"ok\":false,\"error\":\"Empty response\"}";
                            wv.evaluateJavascript(
                                    "window.__onAgAiProfileTestResult && window.__onAgAiProfileTestResult("
                                            + org.json.JSONObject.quote(requestId != null ? requestId : "")
                                            + ", " + safeJson + ");",
                                    null);
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        }, "AgyProfileTest");
        t.setDaemon(true);
        t.start();
    }

    /** Returns live BYOK profile health, cooldowns, and recent auto-failover switch history. */
    @JavascriptInterface
    public String getAiProfileHealth(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.ai.AiModelManager.getProfileHealthJson(appContext);
    }

    /** Clears cooldown/error state for a single BYOK profile or all profiles if profileId is empty. */
    @JavascriptInterface
    public boolean resetAiProfileHealth(String token, String profileId) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        com.agy.ai.AiModelManager.resetProfileHealth(appContext, profileId);
        return true;
    }

    /** Returns redacted Local Hugging Face / llama.cpp state JSON (never exposes raw hfToken). */
    @JavascriptInterface
    public String getLocalLlmState(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        if (appContext == null) {
            return "{\"ok\":false,\"error\":\"Application context unavailable\"}";
        }
        return com.agy.ai.local.LocalLlmManager.getStateJson(appContext).toString();
    }

    /** Starts installing llama-cpp (and optional GPU backend) via pkg and streams events to WebView. */
    @JavascriptInterface
    public void installLocalLlmRuntime(String token, final String backend) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return;
        }
        com.agy.ai.local.LocalLlmManager.installRuntimeAsync(
                appContext,
                backend,
                new com.agy.ai.local.LocalLlmManager.EventEmitter() {
                    @Override
                    public void onEvent(org.json.JSONObject event) {
                        emitLocalLlmEvent(event != null ? event.toString() : "{}");
                    }
                });
    }

    /** Searches Hugging Face Hub GGUF repositories asynchronously. */
    @JavascriptInterface
    public void searchHuggingFaceModels(String token, final String requestId, final String query) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String hfToken = com.agy.ai.local.LocalModelStore.getHfToken(appContext);
                org.json.JSONObject res = com.agy.ai.local.HuggingFaceCatalog.searchModels(query, hfToken);
                dispatchLocalLlmJs(
                        "window.__onAgLocalLlmSearchResult && window.__onAgLocalLlmSearchResult("
                                + escapeJsonForEvaluateJavascript(org.json.JSONObject.quote(requestId != null ? requestId : ""))
                                + ", " + escapeJsonForEvaluateJavascript(res.toString()) + ");");
            }
        }, "AgyHfSearch");
        t.setDaemon(true);
        t.start();
    }

    /** Lists GGUF files in a Hugging Face repository with compatibility metadata asynchronously. */
    @JavascriptInterface
    public void listHuggingFaceRepoFiles(String token, final String requestId, final String repoId) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String hfToken = com.agy.ai.local.LocalModelStore.getHfToken(appContext);
                com.agy.ai.local.LocalModelStore.DeviceResources dev =
                        com.agy.ai.local.LocalModelStore.readDeviceResources(appContext);
                org.json.JSONObject res = com.agy.ai.local.HuggingFaceCatalog.listRepoGgufFiles(
                        repoId, hfToken, dev.totalRamMb, dev.availRamMb, dev.freeStorageMb);
                dispatchLocalLlmJs(
                        "window.__onAgLocalLlmFilesResult && window.__onAgLocalLlmFilesResult("
                                + escapeJsonForEvaluateJavascript(org.json.JSONObject.quote(requestId != null ? requestId : ""))
                                + ", " + escapeJsonForEvaluateJavascript(res.toString()) + ");");
            }
        }, "AgyHfFiles");
        t.setDaemon(true);
        t.start();
    }

    /** Starts a resumable GGUF download and streams progress/completion events to WebView. */
    @JavascriptInterface
    public void downloadLocalLlmModel(String token, final String specJson) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return;
        }
        org.json.JSONObject spec;
        try {
            spec = new org.json.JSONObject(specJson != null ? specJson : "{}");
        } catch (Exception e) {
            emitLocalLlmEvent("{\"type\":\"download_error\",\"error\":\"Invalid download spec JSON\"}");
            return;
        }
        com.agy.ai.local.LocalModelStore.downloadModelAsync(
                appContext,
                spec,
                new com.agy.ai.local.LocalModelStore.DownloadListener() {
                    @Override
                    public void onProgress(String modelId, long downloadedBytes, long totalBytes, double bytesPerSec) {
                        try {
                            org.json.JSONObject ev = new org.json.JSONObject();
                            ev.put("type", "download_progress");
                            ev.put("modelId", modelId);
                            ev.put("downloadedBytes", downloadedBytes);
                            ev.put("totalBytes", totalBytes);
                            ev.put("bytesPerSec", bytesPerSec);
                            emitLocalLlmEvent(ev.toString());
                        } catch (Exception ignored) {
                        }
                    }

                    @Override
                    public void onComplete(String modelId, org.json.JSONObject modelRecord) {
                        com.agy.ai.local.LocalLlmManager.syncAiProfile(appContext);
                        try {
                            org.json.JSONObject ev = new org.json.JSONObject();
                            ev.put("type", "download_complete");
                            ev.put("modelId", modelId);
                            ev.put("model", modelRecord);
                            emitLocalLlmEvent(ev.toString());
                        } catch (Exception ignored) {
                        }
                    }

                    @Override
                    public void onError(String modelId, String error, boolean cancelled) {
                        try {
                            org.json.JSONObject ev = new org.json.JSONObject();
                            ev.put("type", cancelled ? "download_cancelled" : "download_error");
                            ev.put("modelId", modelId);
                            ev.put("error", error != null ? error : "Download failed");
                            emitLocalLlmEvent(ev.toString());
                        } catch (Exception ignored) {
                        }
                    }
                });
    }

    /** Cancels an in-flight local model download. */
    @JavascriptInterface
    public boolean cancelLocalLlmDownload(String token, String modelId) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.ai.local.LocalModelStore.cancelDownload(modelId);
    }

    /** Deletes a downloaded local GGUF model asynchronously (stopping the server first if active) and re-syncs AI profile. */
    @JavascriptInterface
    public String deleteLocalLlmModel(String token, final String modelId) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        if (appContext == null) {
            return "{\"ok\":false,\"error\":\"Application context unavailable\"}";
        }
        final String cleanId = modelId != null ? modelId.trim() : "";
        if (!com.agy.ai.local.LocalModelStore.isSafeModelId(cleanId)) {
            return "{\"ok\":false,\"error\":\"Invalid local model ID\"}";
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (cleanId.equals(com.agy.ai.local.LocalLlmManager.getLoadedModelId())) {
                        com.agy.ai.local.LocalLlmManager.stopServer();
                        emitLocalLlmEvent("{\"type\":\"server_stopped\",\"ok\":true}");
                    }
                    boolean deleted = com.agy.ai.local.LocalModelStore.deleteModel(appContext, cleanId);
                    com.agy.ai.local.LocalLlmManager.syncAiProfile(appContext);
                    org.json.JSONObject ev = new org.json.JSONObject();
                    ev.put("type", "model_deleted");
                    ev.put("ok", deleted);
                    ev.put("modelId", cleanId);
                    if (!deleted) {
                        ev.put("error", "Model file not found or could not be deleted");
                    }
                    emitLocalLlmEvent(ev.toString());
                } catch (Throwable e) {
                    try {
                        org.json.JSONObject ev = new org.json.JSONObject();
                        ev.put("type", "server_error");
                        ev.put("ok", false);
                        ev.put("modelId", cleanId);
                        ev.put("error", e.getMessage() != null ? e.getMessage() : "Failed to delete model");
                        emitLocalLlmEvent(ev.toString());
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "AgyLlamaDelete");
        t.setDaemon(true);
        t.start();
        try {
            org.json.JSONObject res = new org.json.JSONObject();
            res.put("ok", true);
            res.put("deleting", true);
            res.put("modelId", cleanId);
            return res.toString();
        } catch (Exception e) {
            return "{\"ok\":true,\"deleting\":true}";
        }
    }

    /** Starts llama-server asynchronously with the requested model ID (or activeModelId if blank). */
    @JavascriptInterface
    public String startLocalLlmServer(String token, String modelId) {
        return startLocalLlmServerInternal(token, modelId, null, 0);
    }

    /** Starts llama-server asynchronously with explicit runtimeMode and context size override. */
    @JavascriptInterface
    public String startLocalLlmServerWithOptions(String token, String modelId, String runtimeMode, int ctxOverride) {
        return startLocalLlmServerInternal(token, modelId, runtimeMode, ctxOverride);
    }

    private String startLocalLlmServerInternal(String token, String modelId, String runtimeMode, int ctxOverride) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        if (appContext == null) {
            return "{\"ok\":false,\"error\":\"Application context unavailable\"}";
        }
        return com.agy.ai.local.LocalLlmManager.startServerAsync(
                appContext,
                modelId,
                runtimeMode,
                ctxOverride,
                new com.agy.ai.local.LocalLlmManager.EventEmitter() {
                    @Override
                    public void onEvent(org.json.JSONObject event) {
                        emitLocalLlmEvent(event != null ? event.toString() : "{}");
                    }
                }).toString();
    }

    /** Stops the running llama-server process asynchronously without blocking the WebView JS thread. */
    @JavascriptInterface
    public String stopLocalLlmServer(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    com.agy.ai.local.LocalLlmManager.stopServer();
                    emitLocalLlmEvent("{\"type\":\"server_stopped\",\"ok\":true}");
                } catch (Throwable e) {
                    try {
                        org.json.JSONObject ev = new org.json.JSONObject();
                        ev.put("type", "server_error");
                        ev.put("ok", false);
                        ev.put("error", e.getMessage() != null ? e.getMessage() : "Failed to stop llama-server");
                        emitLocalLlmEvent(ev.toString());
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "AgyLlamaStop");
        t.setDaemon(true);
        t.start();
        return "{\"ok\":true,\"stopping\":true}";
    }

    /** Saves local LLM settings (preserving existing hfToken on blank input unless clearHfToken=true). */
    @JavascriptInterface
    public String saveLocalLlmSettings(String token, String settingsJson) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        if (appContext == null) {
            return "{\"ok\":false,\"error\":\"Application context unavailable\"}";
        }
        try {
            org.json.JSONObject patch = new org.json.JSONObject(settingsJson != null ? settingsJson : "{}");
            org.json.JSONObject prevCfg = com.agy.ai.local.LocalModelStore.loadConfig(appContext);
            boolean wasRunning = com.agy.ai.local.LocalLlmManager.isServerRunning();
            String prevLoadedModelId = com.agy.ai.local.LocalLlmManager.getLoadedModelId();

            org.json.JSONObject updatedCfg = com.agy.ai.local.LocalModelStore.updateSettings(appContext, patch);
            com.agy.ai.local.LocalLlmManager.updateIdleTimeoutSec(
                    updatedCfg.optInt("idleTimeoutSec", com.agy.ai.local.LocalModelStore.DEFAULT_IDLE_TIMEOUT_SEC));
            com.agy.ai.local.LocalLlmManager.syncAiProfile(appContext);

            boolean launchParamChanged = prevCfg.optInt("contextSize", 8192) != updatedCfg.optInt("contextSize", 8192)
                    || prevCfg.optInt("threads", 4) != updatedCfg.optInt("threads", 4)
                    || prevCfg.optInt("port", com.agy.ai.local.LocalModelStore.DEFAULT_PORT)
                        != updatedCfg.optInt("port", com.agy.ai.local.LocalModelStore.DEFAULT_PORT)
                    || prevCfg.optInt("reasoningBudget", com.agy.ai.local.LocalModelStore.DEFAULT_REASONING_BUDGET)
                        != updatedCfg.optInt("reasoningBudget", com.agy.ai.local.LocalModelStore.DEFAULT_REASONING_BUDGET)
                    || !prevCfg.optString("kvCacheQuant", "").equalsIgnoreCase(updatedCfg.optString("kvCacheQuant", ""))
                    || !prevCfg.optString("backend", "").equalsIgnoreCase(updatedCfg.optString("backend", ""));
            boolean restartRequired = wasRunning && launchParamChanged;

            org.json.JSONObject state = com.agy.ai.local.LocalLlmManager.getStateJson(appContext);
            state.put("restartRequired", restartRequired);
            if (restartRequired && patch.optBoolean("autoRestart", false) && !prevLoadedModelId.isEmpty()) {
                org.json.JSONObject startRes = com.agy.ai.local.LocalLlmManager.startServerAsync(
                        appContext,
                        prevLoadedModelId,
                        null,
                        0,
                        new com.agy.ai.local.LocalLlmManager.EventEmitter() {
                            @Override
                            public void onEvent(org.json.JSONObject event) {
                                emitLocalLlmEvent(event != null ? event.toString() : "{}");
                            }
                        });
                state.put("restarting", startRes.optBoolean("starting", false));
            }
            return state.toString();
        } catch (org.json.JSONException e) {
            // Never return e.getMessage(): JSONTokener.syntaxError embeds raw settingsJson including hfToken.
            return "{\"ok\":false,\"error\":\"Invalid settings JSON\"}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"Failed to save local LLM settings\"}";
        }
    }

    /**
     * Escapes JSON text for safe embedding as a JS literal inside {@code WebView.evaluateJavascript}.
     * Prevents ES2018 JS SyntaxErrors from U+2028/U+2029 line terminators and closing script tags.
     */
    public static String escapeJsonForEvaluateJavascript(String jsonPayload) {
        String safeJson = (jsonPayload != null && !jsonPayload.trim().isEmpty()) ? jsonPayload : "{}";
        return safeJson
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")
                .replace("</", "<\\/");
    }

    private void emitLocalLlmEvent(String jsonPayload) {
        String safeJson = escapeJsonForEvaluateJavascript(jsonPayload);
        dispatchLocalLlmJs("window.__onAgLocalLlmEvent && window.__onAgLocalLlmEvent(" + safeJson + ");");
    }

    private void dispatchLocalLlmJs(final String script) {
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                android.webkit.WebView wv = act.getWebView();
                if (wv == null) {
                    return;
                }
                try {
                    wv.evaluateJavascript(script, null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** Returns safe multi-account Google OAuth status JSON (never exposes raw tokens). */
    @JavascriptInterface
    public String getGoogleAccounts(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.getAccountsStatusJson(appContext);
    }

    /** Snapshots current account, clears local token file without revoking, and restarts core for new login. */
    @JavascriptInterface
    public String beginAddGoogleAccount(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.beginAddAccount(appContext);
    }

    /**
     * Resumes the saved active/previous Google account directly (no login prompt)
     * when switching back from BYOK mode; falls back to the add-account flow only
     * when no usable saved account token exists.
     */
    @JavascriptInterface
    public String resumeOrAddGoogleAccount(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"switched\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.resumeSavedAccountOrBeginAdd(appContext);
    }

    /** Cancels an in-flight add-account flow and restores the previous account. */
    @JavascriptInterface
    public String cancelAddGoogleAccount(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.cancelAddAccount(appContext);
    }

    /** Manually switches active Google account and restarts core. */
    @JavascriptInterface
    public String switchGoogleAccount(String token, String accountId) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"switched\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.switchToAccount(
                appContext, accountId, "Manual switch", false);
    }

    /** Removes a saved Google account from the vault. */
    @JavascriptInterface
    public String removeGoogleAccount(String token, String accountId) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.removeAccount(appContext, accountId);
    }

    /** Enables or disables a saved Google account for auto-failover. */
    @JavascriptInterface
    public String setGoogleAccountEnabled(String token, String accountId, boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.setAccountEnabled(appContext, accountId, enabled);
    }

    /** Moves a saved Google account up (-1) or down (+1) in failover priority. */
    @JavascriptInterface
    public String moveGoogleAccountPriority(String token, String accountId, int delta) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.moveAccountPriority(appContext, accountId, delta);
    }

    /** Clears cooldown/exhausted state for one account or all accounts if accountId is empty. */
    @JavascriptInterface
    public String resetGoogleAccountCooldown(String token, String accountId) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.resetAccountCooldown(appContext, accountId);
    }

    /** Updates auto-switch toggle and fallback cooldown seconds. */
    @JavascriptInterface
    public String saveGoogleAccountSettings(String token, boolean autoSwitchEnabled, int defaultCooldownSeconds) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.updateSettings(
                appContext, autoSwitchEnabled, defaultCooldownSeconds);
    }

    /** Reports quota exhaustion for the active Google account and triggers auto-switch if eligible. */
    @JavascriptInterface
    public String reportGoogleQuotaExhausted(String token, String modelLabel, String resetTimestamp, String reason) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"switched\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.oauth.GoogleAccountManager.reportQuotaExhausted(
                appContext, modelLabel, resetTimestamp, reason);
    }

    /** Updates active Google account display metadata and quota summary from userStatus. */
    @JavascriptInterface
    public void syncGoogleAccountMetadata(String token, String email, String displayName,
                                          String planName, String quotaSummary) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        com.agy.oauth.GoogleAccountManager.updateUserMetadata(
                appContext, email, displayName, planName, quotaSummary);
    }

    /** Updates active Google account metadata and detailed per-model quota breakdown. */
    @JavascriptInterface
    public void syncGoogleAccountQuotaDetails(String token, String email, String displayName,
                                              String planName, String quotaSummary, String quotaModelsJson) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        com.agy.oauth.GoogleAccountManager.updateUserMetadata(
                appContext, email, displayName, planName, quotaSummary, quotaModelsJson);
    }

    /** Checks whether the core engine is ready after a configuration restart. */
    @JavascriptInterface
    public boolean checkEngineReady(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return engine.isReady();
    }

    /** Returns true if Android native SpeechRecognizer or RecognizerIntent is available. */
    @JavascriptInterface
    public boolean isVoiceRecognitionAvailable() {
        return com.agy.voice.VoiceBridge.isRecognitionAvailable(appContext);
    }

    /** Starts native Android speech-to-text recognition and streams events to window.__onAgVoiceEvent. */
    @JavascriptInterface
    public boolean startVoiceRecognition(String token, String sessionId, boolean continuous, String lang) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return false;
        }
        act.setVoiceSttActive(true);
        com.agy.voice.VoiceBridge.startListening(act, sessionId, continuous, lang);
        return true;
    }

    /** Stops active speech recognition and commits the final transcript. */
    @JavascriptInterface
    public void stopVoiceRecognition(String token, String sessionId) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.setVoiceSttActive(false);
        } else {
            com.agy.core.CoreServerService.releaseWakeLease(com.agy.core.WakeLockHolder.LEASE_VOICE_STT);
        }
        com.agy.voice.VoiceBridge.stopListening(act, sessionId);
    }

    /** Cancels active speech recognition without committing any transcript. */
    @JavascriptInterface
    public void cancelVoiceRecognition(String token, String sessionId) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.setVoiceSttActive(false);
        } else {
            com.agy.core.CoreServerService.releaseWakeLease(com.agy.core.WakeLockHolder.LEASE_VOICE_STT);
        }
        com.agy.voice.VoiceBridge.cancelListening(act, sessionId);
    }

    /** Fallback cloud audio transcription via configured Gemini / Groq / OpenAI API keys. */
    @JavascriptInterface
    public String transcribeAudio(String token, String base64Audio, String mimeType) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.beginVoiceTranscribe();
        } else {
            com.agy.core.CoreServerService.acquireWakeLease(
                    com.agy.core.WakeLockHolder.LEASE_VOICE_TRANSCRIBE,
                    com.agy.core.WakeLockHolder.VOICE_LEASE_TIMEOUT_MS);
        }
        try {
            return com.agy.ai.AiModelManager.transcribeAudio(appContext, base64Audio, mimeType);
        } finally {
            if (act != null) {
                act.endVoiceTranscribe();
            } else {
                com.agy.core.CoreServerService.releaseWakeLease(
                        com.agy.core.WakeLockHolder.LEASE_VOICE_TRANSCRIBE);
            }
        }
    }

    /** Speaks text aloud using Android native TextToSpeech. */
    @JavascriptInterface
    public void speakText(String token, String text, String lang) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        if (text == null || text.isEmpty()) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.setVoiceTtsActive(true);
        } else {
            com.agy.core.CoreServerService.pulseWakeLease(
                    com.agy.core.WakeLockHolder.LEASE_VOICE_TTS,
                    com.agy.core.WakeLockHolder.VOICE_LEASE_TIMEOUT_MS);
        }
        com.agy.voice.VoiceBridge.speakText(appContext, text, lang);
    }

    /** Stops any active TextToSpeech utterance. */
    @JavascriptInterface
    public void stopSpeaking(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.setVoiceTtsActive(false);
        } else {
            com.agy.core.CoreServerService.releaseWakeLease(com.agy.core.WakeLockHolder.LEASE_VOICE_TTS);
        }
        com.agy.voice.VoiceBridge.stopSpeaking();
    }

    /** Lists installed plugins, custom skills, and built-in skills as JSON. */
    @JavascriptInterface
    public String listInstalledCatalogue(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.plugins.CatalogueManager.listInstalledJson(appContext);
    }

    /** Installs a plugin or skill asynchronously and streams progress events to window.__onAgCatalogueEvent. */
    @JavascriptInterface
    public String installCatalogueItem(String token, String itemJson) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.plugins.CatalogueManager.installAsync(appContext, itemJson,
                new com.agy.plugins.CatalogueManager.EventEmitter() {
                    @Override
                    public void emit(final String jobId, final String id, final boolean isPlugin,
                                     final String status, final String message,
                                     final boolean done, final boolean ok) {
                        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
                        if (act == null) {
                            return;
                        }
                        act.runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                android.webkit.WebView wv = act.getWebView();
                                if (wv == null) {
                                    return;
                                }
                                try {
                                    org.json.JSONObject ev = new org.json.JSONObject();
                                    ev.put("jobId", jobId != null ? jobId : "");
                                    ev.put("id", id != null ? id : "");
                                    ev.put("isPlugin", isPlugin);
                                    ev.put("status", status != null ? status : "");
                                    ev.put("message", message != null ? message : "");
                                    ev.put("done", done);
                                    ev.put("ok", ok);
                                    wv.evaluateJavascript(
                                            "window.__onAgCatalogueEvent && window.__onAgCatalogueEvent("
                                                    + ev.toString() + ");",
                                            null);
                                } catch (Throwable ignored) {
                                }
                            }
                        });
                    }
                });
    }

    /** Uninstalls an installed plugin or skill under ~/.gemini/config/{plugins,skills}/<id>. */
    @JavascriptInterface
    public String uninstallCatalogueItem(String token, String id, boolean isPlugin) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.plugins.CatalogueManager.uninstall(appContext, id, isPlugin);
    }

    /** Restarts language_server so newly installed/removed skills and plugins are indexed. */
    @JavascriptInterface
    public boolean restartCoreForCatalogue(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.core.CoreServerService.restartCore(appContext);
    }

    /** Returns saved Desktop Remote Control configs & preferences JSON. */
    @JavascriptInterface
    public String getRemoteConfig(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.remote.RemoteDesktopManager.getConfigJson(appContext);
    }

    /** Saves or updates a Desktop Remote Control entry and returns updated config JSON. */
    @JavascriptInterface
    public String saveRemoteDesktop(String token, String json) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.remote.RemoteDesktopManager.saveDesktopJson(appContext, json);
    }

    /** Deletes a saved Desktop Remote Control entry by id and returns updated config JSON. */
    @JavascriptInterface
    public String deleteRemoteDesktop(String token, String id) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.remote.RemoteDesktopManager.deleteDesktop(appContext, id);
    }

    /** Updates Remote Desktop preferences (e.g. openInApp) and returns updated config JSON. */
    @JavascriptInterface
    public String setRemotePreferences(String token, String json) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        return com.agy.remote.RemoteDesktopManager.setPreferencesJson(appContext, json);
    }

    /** Connects to a Desktop Remote Control session natively inside the Antigravity app. */
    @JavascriptInterface
    public boolean connectRemoteDesktop(String token, String urlOrUuid, String name) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        String uuid = com.agy.remote.RemoteDesktopManager.extractInstanceId(urlOrUuid);
        if (uuid.isEmpty()) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return false;
        }
        act.openRemoteDesktopSession(urlOrUuid, name);
        return true;
    }

    /** Returns the active workspace state JSON ({ activeWorkspace, connected, uuid, name }). */
    @JavascriptInterface
    public String getRemoteWorkspaceState(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        return act != null ? act.getRemoteWorkspaceStateJson()
                : "{\"ok\":true,\"activeWorkspace\":\"local\",\"connected\":false,\"uuid\":\"\",\"name\":\"\"}";
    }

    /** Fetches online Desktop instances asynchronously and posts to window.__onAgRemoteInstancesResult(requestId, data). */
    @JavascriptInterface
    public void fetchRemoteInstancesAsync(String token, String requestId) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.fetchRemoteInstancesAsync(requestId);
        }
    }

    /** Switches immediately back to the local Android workspace while keeping any active Desktop warm. */
    @JavascriptInterface
    public void switchToLocalWorkspace(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.switchToLocalWorkspace();
        }
    }

    /** Disconnects any active in-app Remote Desktop session and returns to Local workspace. */
    @JavascriptInterface
    public void disconnectRemoteDesktop(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.closeRemoteDesktopSession();
        }
    }

    /**
     * Validates a local plugin UID as a strict single path segment.
     * Rejects null/blank, leading dots ({@code .}, {@code ..}, {@code .hidden}), path separators,
     * {@code ..} sequences, or any character outside {@code [a-zA-Z0-9._-]}.
     *
     * @return validated UID, or {@code null} if invalid/unsafe.
     */
    static String sanitizePluginUid(String uid) {
        if (uid == null) {
            return null;
        }
        String trimmed = uid.trim();
        if (trimmed.isEmpty() || trimmed.length() > 128) {
            return null;
        }
        if (trimmed.charAt(0) == '.' || trimmed.contains("..")) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) {
                return null;
            }
        }
        return trimmed;
    }

    /**
     * Resolves a strict child directory for {@code uid} under {@code pluginsDir}, verifying
     * canonical containment via {@link com.agy.util.PathSafety#isInside(java.io.File, java.io.File)}
     * and rejecting the root {@code pluginsDir} itself or symlink escapes.
     */
    static java.io.File resolveSafePluginDir(java.io.File pluginsDir, String uid) throws java.io.IOException {
        if (pluginsDir == null) {
            return null;
        }
        String safeUid = sanitizePluginUid(uid);
        if (safeUid == null) {
            return null;
        }
        java.io.File pluginDir = new java.io.File(pluginsDir, safeUid);
        String canonRoot = pluginsDir.getCanonicalPath();
        String canonTarget = pluginDir.getCanonicalPath();
        if (canonTarget.equals(canonRoot) || !com.agy.util.PathSafety.isInside(pluginsDir, pluginDir)) {
            return null;
        }
        return pluginDir;
    }

    /** Installs a local plugin folder under ~/.gemini/config/plugins/<uid> for Gateway/API Key mode. */
    @JavascriptInterface
    public String installLocalPlugin(String token, String uid, String name, String description) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        try {
            String safeUid = sanitizePluginUid(uid);
            if (safeUid == null) {
                return "{\"ok\":false,\"error\":\"Invalid plugin uid\"}";
            }
            java.io.File pluginsDir = new java.io.File(appContext.getFilesDir(), ".gemini/config/plugins");
            java.io.File pluginDir = resolveSafePluginDir(pluginsDir, safeUid);
            if (pluginDir == null || isSymbolicLink(pluginDir)) {
                return "{\"ok\":false,\"error\":\"Invalid plugin path\"}";
            }
            if (!pluginDir.isDirectory() && !pluginDir.mkdirs()) {
                return "{\"ok\":false,\"error\":\"Cannot create plugin directory\"}";
            }
            if (!com.agy.util.PathSafety.isInside(pluginsDir, pluginDir)) {
                return "{\"ok\":false,\"error\":\"Invalid plugin path\"}";
            }
            org.json.JSONObject meta = new org.json.JSONObject();
            meta.put("uid", safeUid);
            meta.put("name", name != null && !name.isEmpty() ? name : safeUid);
            meta.put("description", description != null ? description : "");
            meta.put("version", "1.0.0");
            com.agy.util.AtomicFileWriter.writeText(
                    new java.io.File(pluginDir, "plugin.json"), meta.toString(2) + "\n");

            java.io.File skillDir = new java.io.File(pluginDir, "skills/" + safeUid);
            if (!com.agy.util.PathSafety.isInside(pluginDir, skillDir) || isSymbolicLink(skillDir)) {
                return "{\"ok\":false,\"error\":\"Invalid skill path\"}";
            }
            if (!skillDir.isDirectory() && !skillDir.mkdirs()) {
                return "{\"ok\":false,\"error\":\"Cannot create skill directory\"}";
            }
            String skillMd = "---\nname: " + safeUid + "\ndescription: "
                    + (description != null ? description.replace("\n", " ") : safeUid)
                    + "\n---\n\n# " + (name != null ? name : safeUid) + "\n\n"
                    + (description != null ? description : "") + "\n";
            com.agy.util.AtomicFileWriter.writeText(new java.io.File(skillDir, "SKILL.md"), skillMd);
            return "{\"ok\":true}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + org.json.JSONObject.quote(e.getMessage()) + "}";
        }
    }

    /** Removes a local plugin folder under ~/.gemini/config/plugins/<uid>. */
    @JavascriptInterface
    public String removeLocalPlugin(String token, String uid) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized bridge call\"}";
        }
        try {
            String safeUid = sanitizePluginUid(uid);
            if (safeUid == null) {
                return "{\"ok\":false,\"error\":\"Invalid plugin uid\"}";
            }
            java.io.File pluginsDir = new java.io.File(appContext.getFilesDir(), ".gemini/config/plugins");
            java.io.File pluginDir = resolveSafePluginDir(pluginsDir, safeUid);
            if (pluginDir == null) {
                return "{\"ok\":false,\"error\":\"Invalid plugin path\"}";
            }
            deleteRecursive(pluginDir);
            return "{\"ok\":true}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + org.json.JSONObject.quote(e.getMessage()) + "}";
        }
    }

    static boolean isSymbolicLink(java.io.File f) {
        if (f == null) {
            return false;
        }
        // 1. Android API 21+ (including API 24-25 where java.nio.file is absent): native lstat(2)
        try {
            android.system.StructStat st = android.system.Os.lstat(f.getPath());
            if (st != null) {
                return android.system.OsConstants.S_ISLNK(st.st_mode);
            }
        } catch (android.system.ErrnoException e) {
            return false;
        } catch (Throwable ignored) {
            // Pure-JVM unit tests using tools/android.jar stubs throw RuntimeException("Stub!")
        }
        // 2. Pure JVM / Android API 26+: java.nio.file.Files.isSymbolicLink (reflection keeps API 24-25 safe)
        try {
            Class<?> filesClass = Class.forName("java.nio.file.Files");
            Class<?> pathClass = Class.forName("java.nio.file.Path");
            Object path = java.io.File.class.getMethod("toPath").invoke(f);
            Object res = filesClass.getMethod("isSymbolicLink", pathClass).invoke(null, path);
            if (res instanceof Boolean) {
                return ((Boolean) res).booleanValue();
            }
        } catch (Throwable ignored) {
        }
        // 3. Conservative canonical-parent fallback
        try {
            java.io.File parent = f.getParentFile();
            java.io.File fileInCanonDir = parent != null
                    ? new java.io.File(parent.getCanonicalFile(), f.getName())
                    : f.getAbsoluteFile();
            return !fileInCanonDir.getCanonicalFile().equals(fileInCanonDir.getAbsoluteFile());
        } catch (java.io.IOException e) {
            return true;
        }
    }

    static void deleteRecursive(java.io.File f) {
        if (f == null) {
            return;
        }
        if (isSymbolicLink(f)) {
            // Unlink the symlink itself without recursing into its target directory.
            f.delete();
            return;
        }
        if (!f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            java.io.File[] children = f.listFiles();
            if (children != null) {
                for (java.io.File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        f.delete();
    }

    /** Triggers native Android tactile haptic feedback on UI interactions. */
    @JavascriptInterface
    public void performHapticFeedback(String token, final String type) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.view.View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
                    if (decor == null) {
                        return;
                    }
                    int feedbackConstant = android.view.HapticFeedbackConstants.VIRTUAL_KEY;
                    if ("long_press".equalsIgnoreCase(type)) {
                        feedbackConstant = android.view.HapticFeedbackConstants.LONG_PRESS;
                    } else if ("tap".equalsIgnoreCase(type) || "light".equalsIgnoreCase(type)) {
                        feedbackConstant = android.view.HapticFeedbackConstants.KEYBOARD_TAP;
                    }
                    decor.performHapticFeedback(feedbackConstant,
                            android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** Shows a short native Android toast message. */
    @JavascriptInterface
    public void showToast(String token, final String message) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        if (message == null || message.trim().isEmpty()) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.widget.Toast.makeText(act, message, android.widget.Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** Writes plain text to the native Android clipboard on the main thread (token-gated). */
    @JavascriptInterface
    public boolean copyToClipboard(String token, final String text) {
        if (!matchesNativeBridgeToken(token) || (clipboardOps == null && appContext == null)) {
            return false;
        }
        final String safeText = text != null ? text : "";
        if (safeText.length() > MAX_CLIPBOARD_CHARS) {
            return false;
        }
        if (clipboardOps != null) {
            try {
                return clipboardOps.writePlainText(safeText);
            } catch (Throwable ignored) {
                return false;
            }
        }
        final java.util.concurrent.atomic.AtomicBoolean ok =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean cancelled =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable task = new Runnable() {
            @Override
            public void run() {
                if (cancelled.get()) {
                    return;
                }
                try {
                    android.content.ClipboardManager cm = resolveClipboardManager();
                    if (cm != null && !cancelled.get()) {
                        android.content.ClipData clip =
                                android.content.ClipData.newPlainText("Antigravity", safeText);
                        cm.setPrimaryClip(clip);
                        ok.set(true);
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        android.os.Handler handler = null;
        Runnable posted = null;
        try {
            android.os.Looper mainLooper = android.os.Looper.getMainLooper();
            if (mainLooper != null && android.os.Looper.myLooper() == mainLooper) {
                task.run();
                return ok.get();
            }
            handler = getMainHandler();
            if (handler == null) {
                return false;
            }
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            posted = new Runnable() {
                @Override
                public void run() {
                    try {
                        task.run();
                    } finally {
                        latch.countDown();
                    }
                }
            };
            if (!handler.post(posted)) {
                return false;
            }
            boolean completed = latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!completed) {
                cancelled.set(true);
                handler.removeCallbacks(posted);
                return false;
            }
            return ok.get();
        } catch (InterruptedException e) {
            cancelled.set(true);
            if (handler != null && posted != null) {
                handler.removeCallbacks(posted);
            }
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Reads plain text from the native Android clipboard on the main thread (token-gated). */
    @JavascriptInterface
    public String readClipboard(String token) {
        if (!matchesNativeBridgeToken(token) || (clipboardOps == null && appContext == null)) {
            return "";
        }
        if (clipboardOps != null) {
            try {
                return clampClipboardText(clipboardOps.readPlainText());
            } catch (Throwable ignored) {
                return "";
            }
        }
        final java.util.concurrent.atomic.AtomicReference<String> result =
                new java.util.concurrent.atomic.AtomicReference<String>("");
        final java.util.concurrent.atomic.AtomicBoolean cancelled =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable task = new Runnable() {
            @Override
            public void run() {
                if (cancelled.get()) {
                    return;
                }
                try {
                    android.content.ClipboardManager cm = resolveClipboardManager();
                    if (cm != null && cm.hasPrimaryClip()) {
                        android.content.ClipData clip = cm.getPrimaryClip();
                        if (clip != null && clip.getItemCount() > 0) {
                            // Plain text only: avoid coerceToText(appContext) which can open
                            // content:// URIs synchronously on the Android main thread.
                            android.content.ClipData.Item item = clip.getItemAt(0);
                            CharSequence cs = item != null ? item.getText() : null;
                            if (cs != null) {
                                result.set(clampClipboardText(cs));
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        android.os.Handler handler = null;
        Runnable posted = null;
        try {
            android.os.Looper mainLooper = android.os.Looper.getMainLooper();
            if (mainLooper != null && android.os.Looper.myLooper() == mainLooper) {
                task.run();
                return result.get();
            }
            handler = getMainHandler();
            if (handler == null) {
                return "";
            }
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            posted = new Runnable() {
                @Override
                public void run() {
                    try {
                        task.run();
                    } finally {
                        latch.countDown();
                    }
                }
            };
            if (!handler.post(posted)) {
                return "";
            }
            boolean completed = latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!completed) {
                cancelled.set(true);
                handler.removeCallbacks(posted);
                return "";
            }
            return result.get();
        } catch (InterruptedException e) {
            cancelled.set(true);
            if (handler != null && posted != null) {
                handler.removeCallbacks(posted);
            }
            Thread.currentThread().interrupt();
            return "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Tracks whether the user is currently interacting with a terminal view so the
     * host WebView can add a native Paste action to the floating selection ActionMode
     * without blocking the UI thread or affecting Conversation selection.
     */
    @JavascriptInterface
    public void setTerminalContextActive(String token, boolean active) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        this.terminalContextActive = active;
    }

    /** Native-only state read synchronously by {@code AgyWebView.startActionMode}. */
    public boolean isTerminalContextActive() {
        return terminalContextActive;
    }

    /** Native-only reset called on page load / activity teardown to prevent stale terminal state. */
    public void resetTerminalContext() {
        this.terminalContextActive = false;
    }

    /**
     * Resolves {@link android.content.ClipboardManager}, preferring the live Activity
     * context on Android 14+ multi-display / virtual-device setups with appContext fallback.
     */
    private android.content.ClipboardManager resolveClipboardManager() {
        MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        Context preferred = (act != null && !act.isFinishing() && !act.isDestroyed()) ? act : appContext;
        android.content.ClipboardManager cm = preferred != null
                ? (android.content.ClipboardManager) preferred.getSystemService(Context.CLIPBOARD_SERVICE)
                : null;
        if (cm == null && preferred != appContext && appContext != null) {
            cm = (android.content.ClipboardManager) appContext.getSystemService(Context.CLIPBOARD_SERVICE);
        }
        return cm;
    }

    /** Returns true when Android notifications are enabled and POST_NOTIFICATIONS (API 33+) is granted. */
    @JavascriptInterface
    public boolean hasNotificationPermission(String token) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return false;
        }
        return com.agy.core.AgentNotificationManager.hasNotificationPermission(appContext);
    }

    /**
     * Ensures notification channels exist and requests Android notification permission
     * (runtime prompt on targetSdk >= 33, or App Notification Settings fallback on
     * API 33+ with targetSdk < 33 and API 26-32 when disabled).
     * Returns {@code true} if an interactive permission/settings flow was launched
     * (result delivered asynchronously to {@code window.__onAgNotificationPermissionResult(granted)}),
     * or {@code false} if unavailable or already granted without launching UI.
     */
    @JavascriptInterface
    public boolean requestNotificationPermission(String token) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return false;
        }
        com.agy.core.AgentNotificationManager.ensureChannelsForContext(appContext);
        if (com.agy.core.AgentNotificationManager.hasNotificationPermission(appContext)) {
            return false;
        }
        int targetSdk = com.agy.core.AgentNotificationManager.resolveTargetSdkVersion(appContext);
        com.agy.core.AgentNotificationManager.PermissionRequestStrategy strategy =
                com.agy.core.AgentNotificationManager.resolvePermissionRequestStrategy(
                        android.os.Build.VERSION.SDK_INT, targetSdk, false);
        if (strategy == com.agy.core.AgentNotificationManager.PermissionRequestStrategy.UNAVAILABLE
                || strategy == com.agy.core.AgentNotificationManager.PermissionRequestStrategy.ALREADY_GRANTED) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return false;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.requestPostNotificationsPermission();
            }
        });
        return true;
    }

    /** Posts a desktop-style native Android agent notification (token-gated, bounded). */
    @JavascriptInterface
    public boolean showAgentNotification(String token, String tag, String title, String body,
                                         boolean silent, String cascadeId) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return false;
        }
        return com.agy.core.AgentNotificationManager.show(
                appContext, tag, title, body, silent, cascadeId);
    }

    /** Cancels a specific native Android agent notification by tag (token-gated). */
    @JavascriptInterface
    public void cancelAgentNotification(String token, String tag) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return;
        }
        com.agy.core.AgentNotificationManager.cancel(appContext, tag);
    }

    /** Cancels all active native Android agent notifications for {@code cascadeId} (token-gated). */
    @JavascriptInterface
    public void cancelAgentNotificationsForConversation(String token, String cascadeId) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return;
        }
        com.agy.core.AgentNotificationManager.cancelByCascadeId(appContext, cascadeId);
    }

    /** Returns true only while MainActivity is resumed and displaying the local Android workspace. */
    @JavascriptInterface
    public boolean isAppInForeground(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return MainActivity.isLocalWorkspaceForeground();
    }

    /** Returns current in-app GitHub Releases updater state JSON (token-gated). */
    @JavascriptInterface
    public String getAppUpdateState(String token) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return "{\"ok\":false,\"lastError\":\"Unauthorized bridge call\"}";
        }
        return com.agy.update.AppUpdateManager.getStateJson(appContext);
    }

    /** Starts an asynchronous check against GitHub Releases (token-gated). */
    @JavascriptInterface
    public String checkForAppUpdates(String token, boolean force) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return "{\"ok\":false,\"lastError\":\"Unauthorized bridge call\"}";
        }
        return com.agy.update.AppUpdateManager.checkForUpdatesAsync(appContext, force);
    }

    /** Starts a resumable download of the available verified APK asset (token-gated). */
    @JavascriptInterface
    public String downloadAppUpdate(String token) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return "{\"ok\":false,\"lastError\":\"Unauthorized bridge call\"}";
        }
        return com.agy.update.AppUpdateManager.startDownloadAsync(appContext);
    }

    /** Cancels an active update APK download, keeping the .part file for resume (token-gated). */
    @JavascriptInterface
    public String cancelAppUpdateDownload(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"lastError\":\"Unauthorized bridge call\"}";
        }
        return com.agy.update.AppUpdateManager.cancelDownload();
    }

    /** Hands a verified downloaded APK to the Android system installer (token-gated). */
    @JavascriptInterface
    public String installAppUpdate(String token) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return "{\"ok\":false,\"lastError\":\"Unauthorized bridge call\"}";
        }
        return com.agy.update.AppUpdateManager.installReadyUpdate(appContext);
    }

    /** Persists updater preferences JSON (autoCheck, includePrereleases) (token-gated). */
    @JavascriptInterface
    public String setAppUpdatePrefs(String token, String prefsJson) {
        if (!matchesNativeBridgeToken(token) || appContext == null) {
            return "{\"ok\":false,\"lastError\":\"Unauthorized bridge call\"}";
        }
        return com.agy.update.AppUpdateManager.updatePreferences(appContext, prefsJson);
    }

    // Native-only helpers used while preparing the trusted app document.
    public boolean isEngineReady() {
        return engine.isReady();
    }

    public int getEnginePort() {
        return engine.getPort();
    }

    public String getEngineBaseUrl() {
        return engine.getBaseUrl();
    }

    public String getCsrfToken() {
        return engine.getCsrfToken();
    }

    public String getHubAuthSecret() {
        return engine.getHubAuthSecret();
    }

    public String getConfig() {
        return config.get();
    }

    /** Native-only token inserted into the trusted top-level document. */
    public String getBlobBridgeToken() {
        return blobBridgeToken;
    }

    /** Saves a downloaded blob only for scripts holding the top-level document token. */
    @JavascriptInterface
    public void saveBlob(String token, String base64Data, String filename, String mimeType) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            com.agy.ui.download.FileDownloader.handleBlobData(
                    act, base64Data, filename, mimeType);
        }
    }

    boolean matchesNativeBridgeToken(String candidate) {
        return matchesTokenConstantTime(blobBridgeToken, candidate);
    }

    static boolean matchesTokenConstantTime(String expectedToken, String candidate) {
        if (expectedToken == null || candidate == null) {
            return false;
        }
        try {
            byte[] expected = expectedToken.getBytes(Charset.forName("UTF-8"));
            byte[] actual = candidate.getBytes(Charset.forName("UTF-8"));
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String createBlobBridgeToken() {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        char[] hex = "0123456789abcdef".toCharArray();
        char[] encoded = new char[random.length * 2];
        for (int i = 0; i < random.length; i++) {
            int value = random[i] & 0xff;
            encoded[i * 2] = hex[value >>> 4];
            encoded[i * 2 + 1] = hex[value & 0x0f];
        }
        return new String(encoded);
    }
}
