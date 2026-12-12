package com.agy.ai.local;

import android.content.Context;
import android.util.Log;

import com.agy.ai.AiModelManager;
import com.agy.ai.AiProfileStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Supervises the local {@code llama-server} binary under {@code $PREFIX/bin/llama-server},
 * handles {@code pkg} installation, GPU-&gt;CPU fallback, health/props probing, idle auto-unload,
 * and synchronization of the {@code local-huggingface} profile in {@link AiModelManager}.
 */
public final class LocalLlmManager {

    private static final String TAG = "LocalLlmManager";
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final long MAX_LOG_BYTES = 2L * 1024L * 1024L;
    private static final int MAX_PROPS_RESPONSE_BYTES = 256 * 1024;
    private static final long IDLE_CHECK_INTERVAL_MS = 30_000L;
    private static final int DEFAULT_START_TIMEOUT_MS = 90_000;

    public static final String LOCAL_PROFILE_ID = "local-huggingface";
    public static final String LOCAL_PROFILE_NAME = "Local Hugging Face (llama.cpp)";

    private static final Object SERVER_LOCK = new Object();
    private static final AtomicBoolean INSTALLING = new AtomicBoolean(false);
    private static final AtomicBoolean STARTING = new AtomicBoolean(false);
    private static final AtomicInteger IN_FLIGHT_REQUESTS = new AtomicInteger(0);

    private static volatile Process serverProcess;
    private static volatile String loadedModelId = "";
    private static volatile String loadedBackend = "";
    private static volatile int activePort = LocalModelStore.DEFAULT_PORT;
    private static volatile int effectiveContextSize = 0;
    private static volatile int requestedContextSize = 0;
    private static volatile String serverState = "stopped"; // stopped | starting | running | error
    private static volatile String lastError = "";
    private static volatile long lastActivityMs = 0L;
    private static volatile long startedAtMs = 0L;
    private static volatile Thread idleWatcherThread;
    private static volatile int idleTimeoutSecCached = LocalModelStore.DEFAULT_IDLE_TIMEOUT_SEC;

    public interface EventEmitter {
        void onEvent(JSONObject event);
    }

    private LocalLlmManager() {
    }

    private static void safeLogW(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static void safeLogI(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static void safeLogE(String msg) {
        try {
            Log.e(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    public static File getPrefixDir(Context ctx) {
        return new File(ctx.getFilesDir(), "usr");
    }

    public static File getLlamaServerBinary(Context ctx) {
        return new File(new File(getPrefixDir(ctx), "bin"), "llama-server");
    }

    public static File getPkgBinary(Context ctx) {
        return new File(new File(getPrefixDir(ctx), "bin"), "pkg");
    }

    public static File getLogFile(Context ctx) {
        File logDir = new File(ctx.getFilesDir(), "logs");
        if (!logDir.exists()) {
            logDir.mkdirs();
        }
        return new File(logDir, "llama-server.log");
    }

    public static boolean isRuntimeInstalled(Context ctx) {
        File bin = getLlamaServerBinary(ctx);
        return bin.isFile() && bin.canExecute();
    }

    public static JSONObject getAvailableBackends(Context ctx) {
        JSONObject out = new JSONObject();
        File libDir = new File(getPrefixDir(ctx), "lib");
        boolean vulkan = new File(libDir, "libggml-vulkan.so").isFile();
        boolean opencl = new File(libDir, "libggml-opencl.so").isFile();
        try {
            out.put("cpu", true);
            out.put("vulkan", vulkan);
            out.put("opencl", opencl);
        } catch (Exception ignored) {
        }
        return out;
    }

    public static void beginRequest() {
        IN_FLIGHT_REQUESTS.incrementAndGet();
        lastActivityMs = System.currentTimeMillis();
    }

    public static void endRequest() {
        int val = IN_FLIGHT_REQUESTS.decrementAndGet();
        if (val < 0) {
            IN_FLIGHT_REQUESTS.set(0);
        }
        lastActivityMs = System.currentTimeMillis();
    }

    static int getInFlightRequestCount() {
        return Math.max(0, IN_FLIGHT_REQUESTS.get());
    }

    static long getLastActivityMsForTest() {
        return lastActivityMs;
    }

    static void resetInFlightForTest() {
        IN_FLIGHT_REQUESTS.set(0);
    }

    /**
     * Pure helper for determining whether the running server should be unloaded for inactivity.
     */
    static boolean shouldUnloadForIdle(long nowMs, long lastRequestMs, int idleTimeoutSec, int inFlight) {
        if (idleTimeoutSec <= 0 || inFlight > 0 || lastRequestMs <= 0L) {
            return false;
        }
        return (nowMs - lastRequestMs) >= (idleTimeoutSec * 1000L);
    }

    /**
     * Builds the canonical {@code llama-server} argv list.
     */
    public static List<String> buildServerCommand(String binaryPath,
                                                  int port,
                                                  String modelPath,
                                                  String modelId,
                                                  int contextSize,
                                                  int threads,
                                                  String kvCacheQuant,
                                                  String backend) {
        List<String> cmd = new ArrayList<>();
        cmd.add(binaryPath);
        cmd.add("--host");
        cmd.add("127.0.0.1");
        cmd.add("--port");
        cmd.add(String.valueOf(port));
        cmd.add("-m");
        cmd.add(modelPath);
        cmd.add("-a");
        cmd.add(modelId);
        cmd.add("-c");
        cmd.add(String.valueOf(contextSize));
        cmd.add("-t");
        cmd.add(String.valueOf(threads));
        cmd.add("-tb");
        cmd.add(String.valueOf(threads));
        cmd.add("--jinja");
        cmd.add("--cache-reuse");
        cmd.add("256");
        cmd.add("-ctk");
        cmd.add(kvCacheQuant);
        cmd.add("-ctv");
        cmd.add(kvCacheQuant);
        cmd.add("--flash-attn");
        cmd.add("auto");
        cmd.add("-ngl");
        cmd.add(isGpuBackend(backend) ? "99" : "0");
        return cmd;
    }

    private static boolean isGpuBackend(String backend) {
        if (backend == null) {
            return false;
        }
        String b = backend.trim().toLowerCase(Locale.US);
        return "vulkan".equals(b) || "opencl".equals(b);
    }

    private static String normalizeRuntimeMode(String runtimeMode) {
        if (runtimeMode == null) {
            return "";
        }
        return runtimeMode.trim().toLowerCase(Locale.US);
    }

    private static boolean isSupportedRuntimeMode(String mode) {
        return "cpu".equals(mode) || "vulkan".equals(mode) || "opencl".equals(mode);
    }

    private static int clampContextSize(int ctxSize) {
        if (ctxSize < 1024) {
            return 1024;
        }
        if (ctxSize > 131072) {
            return 131072;
        }
        return ctxSize;
    }

    public static JSONObject getStatusJsonObject() {
        JSONObject server = new JSONObject();
        try {
            boolean running = isProcessAlive();
            if (!running && "running".equals(serverState)) {
                serverState = "stopped";
                loadedModelId = "";
                loadedBackend = "";
                effectiveContextSize = 0;
                requestedContextSize = 0;
            }
            server.put("state", serverState);
            server.put("running", running);
            server.put("port", activePort);
            server.put("baseUrl", "http://127.0.0.1:" + activePort + "/v1");
            server.put("loadedModelId", loadedModelId);
            server.put("loadedBackend", loadedBackend);
            server.put("effectiveContextSize", effectiveContextSize);
            server.put("inFlightRequests", Math.max(0, IN_FLIGHT_REQUESTS.get()));
            server.put("lastActivityMs", lastActivityMs);
            server.put("startedAtMs", startedAtMs);
            server.put("lastError", lastError);
        } catch (Exception ignored) {
        }
        return server;
    }

    public static JSONObject getStateJson(Context ctx) {
        JSONObject state = new JSONObject();
        try {
            if (ctx == null) {
                state.put("ok", false);
                state.put("error", "Application context unavailable");
                return state;
            }
            LocalModelStore.DeviceResources res = LocalModelStore.readDeviceResources(ctx);
            JSONObject cfg = LocalModelStore.loadConfig(ctx);
            JSONArray downloaded = LocalModelStore.getDownloadedModels(ctx);
            JSONObject runtime = new JSONObject();
            runtime.put("installed", isRuntimeInstalled(ctx));
            runtime.put("installing", INSTALLING.get());
            runtime.put("binaryPath", getLlamaServerBinary(ctx).getAbsolutePath());
            runtime.put("backends", getAvailableBackends(ctx));

            state.put("ok", true);
            state.put("runtime", runtime);
            state.put("server", getStatusJsonObject());
            state.put("settings", LocalModelStore.toRedactedSettingsJson(cfg));
            state.put("device", res.toJson());
            state.put("catalog", HuggingFaceCatalog.getCuratedCatalogJson(
                    res.totalRamMb, res.availRamMb, res.freeStorageMb));
            state.put("models", downloaded);
            state.put("activeDownloads", LocalModelStore.getActiveDownloadsSnapshot());
        } catch (Exception e) {
            try {
                state.put("ok", false);
                state.put("error", "Failed to read local LLM state");
            } catch (Exception ignored) {
            }
        }
        return state;
    }

    public static void installRuntimeAsync(final Context ctx, final String backend, final EventEmitter emitter) {
        if (!INSTALLING.compareAndSet(false, true)) {
            emitEvent(emitter, "install_error", "Runtime installation is already in progress.");
            return;
        }
        final String normBackend = backend != null ? backend.trim().toLowerCase(Locale.US) : "cpu";
        final String extraPkg;
        if ("vulkan".equals(normBackend)) {
            extraPkg = "llama-cpp-backend-vulkan";
        } else if ("opencl".equals(normBackend)) {
            extraPkg = "llama-cpp-backend-opencl";
        } else {
            extraPkg = "";
        }

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File homeDir = ctx.getFilesDir();
                    File prefixDir = getPrefixDir(ctx);
                    File pkgBin = getPkgBinary(ctx);
                    if (!pkgBin.isFile()) {
                        throw new IOException("Package manager binary not found at " + pkgBin.getAbsolutePath());
                    }
                    String installCmd = "pkg update && pkg install llama-cpp"
                            + (extraPkg.isEmpty() ? "" : " " + extraPkg);
                    emitEvent(emitter, "install_start", "Running: " + installCmd);

                    ProcessBuilder pb = new ProcessBuilder(
                            new File(new File(prefixDir, "bin"), "bash").getAbsolutePath(),
                            "-c",
                            installCmd);
                    Map<String, String> env = pb.environment();
                    env.put("HOME", homeDir.getAbsolutePath());
                    env.put("PREFIX", prefixDir.getAbsolutePath());
                    env.put("PATH", new File(prefixDir, "bin").getAbsolutePath() + ":/system/bin");
                    env.put("LD_LIBRARY_PATH", new File(prefixDir, "lib").getAbsolutePath());
                    pb.directory(homeDir);
                    pb.redirectErrorStream(true);

                    Process proc = pb.start();
                    BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), UTF_8));
                    try {
                        String line;
                        while ((line = br.readLine()) != null) {
                            emitEvent(emitter, "install_log", line);
                        }
                    } finally {
                        try {
                            br.close();
                        } catch (IOException ignored) {
                        }
                    }
                    int exitCode = proc.waitFor();
                    if (exitCode != 0) {
                        throw new IOException("pkg install exited with code " + exitCode);
                    }
                    if (!isRuntimeInstalled(ctx)) {
                        throw new IOException("llama-server binary not found after installation.");
                    }
                    JSONObject done = new JSONObject();
                    done.put("type", "install_done");
                    done.put("ok", true);
                    done.put("backend", normBackend);
                    done.put("binaryPath", getLlamaServerBinary(ctx).getAbsolutePath());
                    if (emitter != null) {
                        emitter.onEvent(done);
                    }
                } catch (Exception e) {
                    emitEvent(emitter, "install_error", e.getMessage() != null ? e.getMessage() : "Install failed");
                } finally {
                    INSTALLING.set(false);
                }
            }
        }, "AgyLlamaInstall");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Ensures the requested local model is loaded and healthy on {@code 127.0.0.1}.
     * Used by {@code CloudCodeHybridProxy} for lazy on-demand startup.
     */
    public static boolean ensureModelLoadedForRequest(Context ctx, String modelId, int timeoutMs) {
        if (ctx == null) {
            return false;
        }
        String targetModelId = modelId != null ? modelId.trim() : "";
        if (targetModelId.isEmpty()) {
            JSONObject cfg = LocalModelStore.loadConfig(ctx);
            targetModelId = cfg.optString("activeModelId", "").trim();
        }
        if (targetModelId.isEmpty()) {
            return false;
        }
        if (isProcessAlive() && targetModelId.equals(loadedModelId) && probeHealth(activePort)) {
            lastActivityMs = System.currentTimeMillis();
            return true;
        }
        JSONObject res = startServer(ctx, targetModelId, timeoutMs > 0 ? timeoutMs : DEFAULT_START_TIMEOUT_MS);
        return res.optBoolean("ok", false);
    }

    public static JSONObject startServer(Context ctx, String modelId) {
        return startServer(ctx, modelId, null, 0, DEFAULT_START_TIMEOUT_MS);
    }

    public static JSONObject startServer(Context ctx, String modelId, int timeoutMs) {
        return startServer(ctx, modelId, null, 0, timeoutMs);
    }

    /**
     * Non-blocking asynchronous server startup for WebView/UI bridge calls.
     * Validates inputs synchronously without holding {@code SERVER_LOCK}, returns immediately,
     * and emits {@code server_starting}, {@code server_started}, or {@code server_error} events.
     */
    public static JSONObject startServerAsync(final Context ctx,
                                              final String modelId,
                                              final String runtimeMode,
                                              final int ctxOverride,
                                              final EventEmitter emitter) {
        JSONObject result = new JSONObject();
        boolean acquiredStartSlot = false;
        try {
            if (ctx == null) {
                result.put("ok", false);
                result.put("error", "Application context unavailable.");
                return result;
            }
            if (STARTING.get() || "starting".equals(serverState)) {
                result.put("ok", false);
                result.put("error", "Local LLM server startup is already in progress.");
                return result;
            }
            if (!isRuntimeInstalled(ctx)) {
                result.put("ok", false);
                result.put("error", "llama-server is not installed. Install it from Local Models settings.");
                return result;
            }

            JSONObject cfg = LocalModelStore.loadConfig(ctx);
            final String targetId = (modelId != null && !modelId.trim().isEmpty())
                    ? modelId.trim()
                    : cfg.optString("activeModelId", "").trim();
            if (!LocalModelStore.isSafeModelId(targetId)) {
                result.put("ok", false);
                result.put("error", "No valid local model selected.");
                return result;
            }

            String reqMode = normalizeRuntimeMode(runtimeMode);
            final String targetBackend;
            if (reqMode.isEmpty()) {
                targetBackend = normalizeRuntimeMode(cfg.optString("backend", LocalModelStore.DEFAULT_BACKEND));
            } else if (isSupportedRuntimeMode(reqMode)) {
                targetBackend = reqMode;
            } else {
                result.put("ok", false);
                result.put("error", "Unsupported runtime mode: " + reqMode);
                return result;
            }

            final int targetCtx = ctxOverride > 0
                    ? clampContextSize(ctxOverride)
                    : clampContextSize(cfg.optInt("contextSize", 8192));
            final int port = cfg.optInt("port", LocalModelStore.DEFAULT_PORT);

            JSONObject record = LocalModelStore.findDownloadedModel(ctx, targetId);
            if (record == null) {
                result.put("ok", false);
                result.put("error", "Model not found on disk: " + targetId);
                return result;
            }
            File modelFile = LocalModelStore.getModelFile(ctx, targetId);
            if (!LocalModelStore.isValidGgufHeader(modelFile)) {
                result.put("ok", false);
                result.put("error", "Model file is corrupted (invalid GGUF header): " + modelFile.getName());
                return result;
            }

            boolean ctxMatches = (effectiveContextSize == targetCtx)
                    || (requestedContextSize > 0 && requestedContextSize == targetCtx);
            if (isProcessAlive()
                    && "running".equals(serverState)
                    && targetId.equals(loadedModelId)
                    && targetBackend.equalsIgnoreCase(loadedBackend)
                    && port == activePort
                    && ctxMatches) {
                lastActivityMs = System.currentTimeMillis();
                result.put("ok", true);
                result.put("alreadyRunning", true);
                result.put("status", getStatusJsonObject());
                return result;
            }

            if (!STARTING.compareAndSet(false, true)) {
                result.put("ok", false);
                result.put("error", "Local LLM server startup is already in progress.");
                return result;
            }
            acquiredStartSlot = true;
            if ("starting".equals(serverState)) {
                STARTING.set(false);
                acquiredStartSlot = false;
                result.put("ok", false);
                result.put("error", "Local LLM server startup is already in progress.");
                return result;
            }
            serverState = "starting";
            lastError = "";

            final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (emitter != null) {
                            try {
                                JSONObject ev = new JSONObject();
                                ev.put("type", "server_starting");
                                ev.put("modelId", targetId);
                                ev.put("runtimeMode", targetBackend);
                                emitter.onEvent(ev);
                            } catch (Exception ignored) {
                            }
                        }

                        JSONObject startRes = startServer(
                                appCtx, targetId, targetBackend, targetCtx, DEFAULT_START_TIMEOUT_MS);
                        if (emitter != null) {
                            try {
                                JSONObject ev = new JSONObject();
                                if (startRes.optBoolean("ok", false)) {
                                    ev.put("type", "server_started");
                                    ev.put("ok", true);
                                    ev.put("modelId", targetId);
                                    ev.put("status", getStatusJsonObject());
                                } else {
                                    ev.put("type", "server_error");
                                    ev.put("ok", false);
                                    ev.put("modelId", targetId);
                                    ev.put("error", startRes.optString("error", "Failed to start llama-server"));
                                }
                                emitter.onEvent(ev);
                            } catch (Exception ignored) {
                            }
                        }
                    } catch (Throwable tErr) {
                        serverState = "error";
                        lastError = tErr.getMessage() != null ? tErr.getMessage() : "Failed to start llama-server";
                        if (emitter != null) {
                            try {
                                JSONObject ev = new JSONObject();
                                ev.put("type", "server_error");
                                ev.put("ok", false);
                                ev.put("modelId", targetId);
                                ev.put("error", lastError);
                                emitter.onEvent(ev);
                            } catch (Exception ignored) {
                            }
                        }
                    } finally {
                        STARTING.set(false);
                    }
                }
            }, "AgyLlamaStart");
            t.setDaemon(true);
            t.start();
            acquiredStartSlot = false;

            result.put("ok", true);
            result.put("starting", true);
            result.put("modelId", targetId);
            return result;
        } catch (Exception e) {
            if (acquiredStartSlot) {
                serverState = "error";
                STARTING.set(false);
            }
            try {
                result.put("ok", false);
                result.put("error", e.getMessage() != null ? e.getMessage() : "Failed to start llama-server");
            } catch (Exception ignored) {
            }
            return result;
        }
    }

    public static JSONObject startServer(Context ctx,
                                         String modelId,
                                         String runtimeMode,
                                         int ctxOverride,
                                         int timeoutMs) {
        JSONObject result = new JSONObject();
        synchronized (SERVER_LOCK) {
            try {
                if (ctx == null) {
                    lastError = "Application context unavailable.";
                    serverState = "error";
                    result.put("ok", false);
                    result.put("error", lastError);
                    return result;
                }
                if (!isRuntimeInstalled(ctx)) {
                    lastError = "llama-server is not installed. Install it from Local Models settings.";
                    serverState = "error";
                    result.put("ok", false);
                    result.put("error", lastError);
                    return result;
                }
                JSONObject cfg = LocalModelStore.loadConfig(ctx);
                String targetId = (modelId != null && !modelId.trim().isEmpty())
                        ? modelId.trim()
                        : cfg.optString("activeModelId", "").trim();
                if (!LocalModelStore.isSafeModelId(targetId)) {
                    throw new IllegalArgumentException("No valid local model selected.");
                }
                JSONObject record = LocalModelStore.findDownloadedModel(ctx, targetId);
                if (record == null) {
                    throw new IOException("Model not found on disk: " + targetId);
                }
                File modelFile = LocalModelStore.getModelFile(ctx, targetId);
                if (!LocalModelStore.isValidGgufHeader(modelFile)) {
                    throw new IOException("Model file is corrupted (invalid GGUF header): " + modelFile.getName());
                }

                int port = cfg.optInt("port", LocalModelStore.DEFAULT_PORT);
                int ctxSize = ctxOverride > 0
                        ? clampContextSize(ctxOverride)
                        : clampContextSize(cfg.optInt("contextSize", 8192));
                int threads = cfg.optInt("threads", LocalModelStore.defaultThreads());
                String kvQuant = cfg.optString("kvCacheQuant", LocalModelStore.DEFAULT_KV_CACHE_QUANT);
                String reqMode = normalizeRuntimeMode(runtimeMode);
                String requestedBackend;
                if (reqMode.isEmpty()) {
                    requestedBackend = cfg.optString("backend", LocalModelStore.DEFAULT_BACKEND);
                } else if (isSupportedRuntimeMode(reqMode)) {
                    requestedBackend = reqMode;
                } else {
                    throw new IllegalArgumentException("Unsupported runtime mode: " + reqMode);
                }
                idleTimeoutSecCached = cfg.optInt("idleTimeoutSec", LocalModelStore.DEFAULT_IDLE_TIMEOUT_SEC);

                boolean ctxMatches = (effectiveContextSize == ctxSize)
                        || (requestedContextSize > 0 && requestedContextSize == ctxSize);
                if (isProcessAlive()
                        && targetId.equals(loadedModelId)
                        && requestedBackend.equalsIgnoreCase(loadedBackend)
                        && port == activePort
                        && ctxMatches
                        && probeHealth(port)) {
                    lastActivityMs = System.currentTimeMillis();
                    result.put("ok", true);
                    result.put("alreadyRunning", true);
                    result.put("modelId", targetId);
                    result.put("port", port);
                    result.put("effectiveContextSize", effectiveContextSize);
                    result.put("status", getStatusJsonObject());
                    return result;
                }

                stopServerLocked();

                serverState = "starting";
                lastError = "";
                activePort = port;

                boolean started = launchAndWaitHealthyLocked(
                        ctx, modelFile, targetId, port, ctxSize, threads, kvQuant, requestedBackend, timeoutMs);
                String usedBackend = requestedBackend;

                if (!started && isGpuBackend(requestedBackend)) {
                    safeLogW("llama-server failed to start with backend=" + requestedBackend + ", falling back to cpu");
                    stopServerLocked();
                    usedBackend = "cpu";
                    started = launchAndWaitHealthyLocked(
                            ctx, modelFile, targetId, port, ctxSize, threads, kvQuant, "cpu", timeoutMs);
                }

                if (!started) {
                    stopServerLocked();
                    serverState = "error";
                    if (lastError.isEmpty()) {
                        lastError = "llama-server failed to become healthy within timeout.";
                    }
                    result.put("ok", false);
                    result.put("error", lastError);
                    return result;
                }

                loadedModelId = targetId;
                loadedBackend = usedBackend;
                serverState = "running";
                startedAtMs = System.currentTimeMillis();
                lastActivityMs = startedAtMs;
                int probedCtx = readEffectiveContextFromProps(port);
                requestedContextSize = ctxSize;
                effectiveContextSize = probedCtx > 0 ? probedCtx : ctxSize;

                // Persist active model choice
                JSONObject patch = new JSONObject();
                patch.put("activeModelId", targetId);
                LocalModelStore.updateSettings(ctx, patch);

                ensureIdleWatcherStarted();
                syncAiProfile(ctx);

                result.put("ok", true);
                result.put("modelId", targetId);
                result.put("backend", usedBackend);
                result.put("port", port);
                result.put("effectiveContextSize", effectiveContextSize);
                result.put("fallbackToCpu", isGpuBackend(requestedBackend) && "cpu".equals(usedBackend));
                result.put("status", getStatusJsonObject());
                return result;
            } catch (Exception e) {
                lastError = e.getMessage() != null ? e.getMessage() : "Failed to start llama-server";
                serverState = "error";
                try {
                    result.put("ok", false);
                    result.put("error", lastError);
                } catch (Exception ignored) {
                }
                return result;
            }
        }
    }

    private static boolean launchAndWaitHealthyLocked(Context ctx,
                                                      File modelFile,
                                                      String modelId,
                                                      int port,
                                                      int ctxSize,
                                                      int threads,
                                                      String kvQuant,
                                                      String backend,
                                                      int timeoutMs) throws IOException {
        File prefixDir = getPrefixDir(ctx);
        File binary = getLlamaServerBinary(ctx);
        List<String> cmd = buildServerCommand(
                binary.getAbsolutePath(),
                port,
                modelFile.getAbsolutePath(),
                modelId,
                ctxSize,
                threads,
                kvQuant,
                backend);

        File logFile = getLogFile(ctx);
        rotateLogIfNeeded(logFile);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = pb.environment();
        env.put("HOME", ctx.getFilesDir().getAbsolutePath());
        env.put("PREFIX", prefixDir.getAbsolutePath());
        env.put("LD_LIBRARY_PATH", new File(prefixDir, "lib").getAbsolutePath());
        pb.directory(ctx.getFilesDir());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));

        Process proc = pb.start();
        serverProcess = proc;

        long deadline = System.currentTimeMillis() + Math.max(5_000, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (!isAlive(proc)) {
                int exitCode = -1;
                try {
                    exitCode = proc.exitValue();
                } catch (Exception ignored) {
                }
                lastError = "llama-server exited with code " + exitCode + " (backend=" + backend + "). Check logs/llama-server.log.";
                return false;
            }
            if (probeHealth(port)) {
                return true;
            }
            try {
                Thread.sleep(300L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lastError = "Interrupted while waiting for llama-server startup.";
                return false;
            }
        }
        lastError = "Timed out waiting for llama-server /health on port " + port;
        return false;
    }

    public static void stopServer() {
        synchronized (SERVER_LOCK) {
            stopServerLocked();
            serverState = "stopped";
            lastError = "";
        }
    }

    private static void stopServerLocked() {
        Process proc = serverProcess;
        serverProcess = null;
        if (proc != null) {
            try {
                proc.destroy();
                if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (Throwable ignored) {
                try {
                    proc.destroyForcibly();
                } catch (Throwable ignored2) {
                }
            }
        }
        loadedModelId = "";
        loadedBackend = "";
        effectiveContextSize = 0;
        requestedContextSize = 0;
        if (!"error".equals(serverState)) {
            serverState = "stopped";
        }
    }

    private static boolean isProcessAlive() {
        Process proc = serverProcess;
        return proc != null && isAlive(proc);
    }

    private static boolean isAlive(Process proc) {
        try {
            return proc.isAlive();
        } catch (Throwable t) {
            try {
                proc.exitValue();
                return false;
            } catch (IllegalThreadStateException e) {
                return true;
            }
        }
    }

    private static void rotateLogIfNeeded(File logFile) {
        try {
            if (logFile.isFile() && logFile.length() > MAX_LOG_BYTES) {
                File prev = new File(logFile.getAbsolutePath() + ".1");
                if (prev.exists()) {
                    prev.delete();
                }
                logFile.renameTo(prev);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean probeHealth(int port) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/health").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1_000);
            conn.setReadTimeout(1_500);
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static int readEffectiveContextFromProps(int port) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/props").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1_500);
            conn.setReadTimeout(2_000);
            if (conn.getResponseCode() != 200) {
                return 0;
            }
            in = conn.getInputStream();
            return parseEffectiveContextFromStream(in);
        } catch (Exception e) {
            return 0;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    static int parseEffectiveContextFromStream(InputStream in) {
        if (in == null) {
            return 0;
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_PROPS_RESPONSE_BYTES) {
                    return 0;
                }
                bos.write(buf, 0, n);
            }
            JSONObject props = new JSONObject(new String(bos.toByteArray(), UTF_8));
            JSONObject gen = props.optJSONObject("default_generation_settings");
            if (gen != null && gen.optInt("n_ctx", 0) > 0) {
                return gen.optInt("n_ctx", 0);
            }
            return props.optInt("n_ctx", 0);
        } catch (Exception e) {
            return 0;
        }
    }

    private static void ensureIdleWatcherStarted() {
        if (idleWatcherThread != null && idleWatcherThread.isAlive()) {
            return;
        }
        Thread watcher = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(IDLE_CHECK_INTERVAL_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    synchronized (SERVER_LOCK) {
                        if (!isProcessAlive()) {
                            return;
                        }
                        if (shouldUnloadForIdle(
                                System.currentTimeMillis(),
                                lastActivityMs,
                                idleTimeoutSecCached,
                                IN_FLIGHT_REQUESTS.get())) {
                            safeLogI("Unloading idle llama-server after " + idleTimeoutSecCached + "s");
                            stopServerLocked();
                            serverState = "stopped";
                            return;
                        }
                    }
                }
            }
        }, "AgyLlamaIdleWatcher");
        watcher.setDaemon(true);
        idleWatcherThread = watcher;
        watcher.start();
    }

    /**
     * Synchronizes the managed {@code local-huggingface} profile inside {@link AiModelManager}.
     */
    public static boolean syncAiProfile(Context ctx) {
        if (ctx == null) {
            return false;
        }
        try {
            String raw = AiModelManager.getConfigJson(ctx);
            JSONObject existingCfg = (raw != null && !raw.trim().isEmpty()) ? new JSONObject(raw) : new JSONObject();
            JSONObject localCfg = LocalModelStore.loadConfig(ctx);
            JSONArray downloaded = LocalModelStore.getDownloadedModels(ctx);
            int ctxSize = effectiveContextSize > 0
                    ? effectiveContextSize
                    : localCfg.optInt("contextSize", 8192);
            JSONObject updated = buildProfileConfig(existingCfg, localCfg, downloaded, ctxSize);
            return AiModelManager.saveConfigJson(ctx, updated.toString());
        } catch (Exception e) {
            safeLogE("Failed to sync local-huggingface AI profile (" + e.getClass().getSimpleName() + ")");
            return false;
        }
    }

    /**
     * Pure helper that upserts or removes {@code local-huggingface} in the provided AiModelManager config JSON.
     */
    static JSONObject buildProfileConfig(JSONObject existingCfg,
                                           JSONObject localCfg,
                                           JSONArray downloadedModels,
                                           int ctxSize) {
        JSONObject cfg;
        try {
            cfg = existingCfg != null ? new JSONObject(existingCfg.toString()) : new JSONObject();
            JSONArray oldProfiles = cfg.optJSONArray("profiles");
            JSONArray newProfiles = new JSONArray();
            boolean hadLocalProfile = false;
            if (oldProfiles != null) {
                for (int i = 0; i < oldProfiles.length(); i++) {
                    JSONObject p = oldProfiles.optJSONObject(i);
                    if (p == null) {
                        continue;
                    }
                    if (LOCAL_PROFILE_ID.equals(p.optString("id", ""))) {
                        hadLocalProfile = true;
                    } else {
                        newProfiles.put(p);
                    }
                }
            }

            JSONArray modelsArr = new JSONArray();
            int safeCtx = ctxSize > 0 ? clampContextSize(ctxSize) : 8192;
            int maxOutputTokens = Math.min(4096, Math.max(512, safeCtx / 2));
            if (downloadedModels != null && downloadedModels.length() > 0) {
                for (int i = 0; i < downloadedModels.length(); i++) {
                    JSONObject m = downloadedModels.optJSONObject(i);
                    if (m == null) {
                        continue;
                    }
                    String mid = m.optString("id", m.optString("modelId", "")).trim();
                    if (mid.isEmpty()) {
                        continue;
                    }
                    String disp = m.optString("displayName", "").trim();
                    if (disp.isEmpty()) {
                        disp = mid;
                    }
                    JSONObject modelObj = new JSONObject();
                    modelObj.put("modelId", mid);
                    modelObj.put("displayName", disp);
                    modelObj.put("enabled", true);
                    modelObj.put("maxTokens", safeCtx);
                    modelObj.put("maxOutputTokens", maxOutputTokens);
                    modelObj.put("supportsThinking", m.optBoolean("supportsThinking", false));
                    modelObj.put("supportsImages", m.optBoolean("supportsImages", false));
                    modelsArr.put(modelObj);
                }
            }

            if (modelsArr.length() > 0) {
                boolean hasOtherUsable = false;
                JSONObject probeOther = new JSONObject();
                probeOther.put("profiles", newProfiles);
                for (AiProfileStore.ProfileSpec spec : AiProfileStore.extractSpecs(probeOther)) {
                    if (AiProfileStore.isUsableProfile(spec)) {
                        hasOtherUsable = true;
                        break;
                    }
                }

                int port = localCfg != null ? localCfg.optInt("port", LocalModelStore.DEFAULT_PORT) : LocalModelStore.DEFAULT_PORT;
                boolean compactPrompt = localCfg == null || localCfg.optBoolean("compactLocalPrompt", true);
                int maxLocalTools = localCfg != null
                        ? localCfg.optInt("maxLocalTools", LocalModelStore.DEFAULT_MAX_LOCAL_TOOLS)
                        : LocalModelStore.DEFAULT_MAX_LOCAL_TOOLS;
                if (maxLocalTools < AiProfileStore.MIN_LOCAL_TOOLS) {
                    maxLocalTools = AiProfileStore.MIN_LOCAL_TOOLS;
                }
                if (maxLocalTools > AiProfileStore.MAX_LOCAL_TOOLS) {
                    maxLocalTools = AiProfileStore.MAX_LOCAL_TOOLS;
                }

                JSONObject profile = new JSONObject();
                profile.put("id", LOCAL_PROFILE_ID);
                profile.put("name", LOCAL_PROFILE_NAME);
                profile.put("providerId", "custom");
                profile.put("apiKey", "");
                profile.put("baseUrl", "http://127.0.0.1:" + port + "/v1");
                profile.put("wireProtocol", "openai");
                profile.put("enabled", true);
                profile.put("managedLocalLlm", true);
                profile.put("compactLocalPrompt", compactPrompt);
                profile.put("maxLocalTools", maxLocalTools);
                profile.put("models", modelsArr);
                newProfiles.put(profile);

                // Ensure local models appear in the Model Picker even if cloud BYOK was never enabled.
                cfg.put("enabled", true);
                if (hasOtherUsable) {
                    cfg.put("multiProviderMode", true);
                } else {
                    cfg.put("activeProfileId", LOCAL_PROFILE_ID);
                }
            } else {
                if (LOCAL_PROFILE_ID.equals(cfg.optString("activeProfileId", ""))) {
                    cfg.put("activeProfileId", "");
                }
                if (hadLocalProfile && newProfiles.length() == 0) {
                    cfg.put("enabled", false);
                }
            }
            cfg.put("profiles", newProfiles);
            return cfg;
        } catch (Exception e) {
            return existingCfg != null ? existingCfg : new JSONObject();
        }
    }

    private static void emitEvent(EventEmitter emitter, String type, String message) {
        if (emitter == null) {
            return;
        }
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", type);
            ev.put("message", message != null ? message : "");
            emitter.onEvent(ev);
        } catch (Exception ignored) {
        }
    }
}
