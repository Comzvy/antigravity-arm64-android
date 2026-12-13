package com.agy.core;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import com.agy.runtime.OverlaySync;
import com.agy.runtime.RuntimeManager;
import com.agy.util.StreamDrain;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Foreground host for the patched core (language_server). Manages adaptive
 * lease-based wake/Wi-Fi locks, streams the process log to files/logs/core.log,
 * and publishes serverUrl once ready.
 */
public final class CoreServerService extends Service {

    private static final String TAG = "CoreServer";
    /**
     * Upper bound the stop path waits for {@code llama-server} teardown before scheduling the
     * process exit. {@code stopServerLocked()} issues {@code destroy()} as soon as it acquires
     * SERVER_LOCK, then grants a 3 s grace before {@code destroyForcibly()}; 8 s covers that plus
     * normal contention. It does NOT cover SERVER_LOCK being held by an in-flight model load
     * (DEFAULT_START_TIMEOUT_MS = 90 s) — see the note in {@link #handleStopApp()}.
     */
    private static final long LLAMA_STOP_JOIN_MS = 8000L;
    public static final String ACTION_STOP_APP =
            com.agy.BuildConfig.APPLICATION_ID + ".action.STOP_APP";
    public static final String ACTION_REPOST_NOTIFICATION =
            com.agy.BuildConfig.APPLICATION_ID + ".action.REPOST_NOTIFICATION";

    private static volatile CoreServerService activeService;
    private static Handler processExitHandler;
    private static Runnable pendingProcessExit;

    private RuntimeManager runtime;
    private volatile WakeLockHolder wakeLock;
    private volatile OpenUrlWatcher openUrlWatcher;
    private volatile CoreProcessSupervisor supervisor;
    private volatile com.agy.log.LogRingBuffer logBuffer;
    private volatile com.agy.gateway.SystemGatewayServer gatewayServer;
    private volatile com.agy.browser.AgentBrowserCdpRouter browserCdpRouter;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cleanedUp = new AtomicBoolean(false);
    /**
     * Guards the publish+launch of the core supervisor against a concurrent teardown, so a Stop
     * that lands mid-startup can never leave an orphan {@code language_server} behind.
     */
    private final Object lifecycleLock = new Object();
    private volatile Thread llamaStopThread;
    private volatile boolean destroyed;
    private volatile boolean stoppingByUser;

    private static Handler getProcessExitHandler() {
        if (processExitHandler == null) {
            processExitHandler = new Handler(Looper.getMainLooper());
        }
        return processExitHandler;
    }

    /** Cancels any scheduled process termination when the app or service restarts. */
    public static synchronized void cancelPendingProcessExit() {
        if (pendingProcessExit != null && processExitHandler != null) {
            processExitHandler.removeCallbacks(pendingProcessExit);
            pendingProcessExit = null;
        }
    }

    private static synchronized void scheduleProcessExit() {
        cancelPendingProcessExit();
        pendingProcessExit = new Runnable() {
            @Override
            public void run() {
                synchronized (CoreServerService.class) {
                    pendingProcessExit = null;
                }
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        };
        getProcessExitHandler().postDelayed(pendingProcessExit, 250);
    }

    /** Restarts the running core process or starts CoreServerService if not running. */
    public static boolean restartCore(android.content.Context context) {
        CoreServerService svc = activeService;
        if (svc != null && !svc.destroyed && svc.supervisor != null) {
            svc.supervisor.restart();
            com.agy.ui.MainActivity.notifyCoreRestarting();
            return true;
        }
        if (svc != null && svc.restartPipeline()) {
            // Supervisor never came up (startup failed earlier): re-run the pipeline instead of
            // bouncing the whole service, so "tap to retry" on the notification really retries.
            com.agy.ui.MainActivity.notifyCoreRestarting();
            return true;
        }
        if (context != null) {
            CoreRuntimeState.restarting = true;
            CoreRuntimeState.serverUrl = null;
            CoreServiceLauncher.start(context.getApplicationContext());
            com.agy.ui.MainActivity.notifyCoreRestarting();
            return true;
        }
        return false;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        cancelPendingProcessExit();
        destroyed = false;
        stoppingByUser = false;
        cleanedUp.set(false);

        // V4: post the foreground notification before anything that can block, so
        // startForeground() lands well inside the 5 s ForegroundServiceDidNotStartInTime
        // budget instead of queueing behind the gateway bind (up to 2 s) and CDP start.
        ForegroundNotification.start(this, "Core running");

        WakeLockHolder holder = new WakeLockHolder();
        holder.bind(this);
        holder.setBackgroundStreamingListener(new WakeLockHolder.BackgroundStreamingListener() {
            @Override
            public void onStreamingBecameIdle() {
                com.agy.ui.MainActivity.onBackgroundStreamingIdle();
            }
        });
        if (com.agy.ui.MainActivity.isForegroundActive()) {
            holder.pulseLease(WakeLockHolder.LEASE_FOREGROUND,
                    WakeLockHolder.FOREGROUND_LEASE_TIMEOUT_MS);
        }
        wakeLock = holder;
        activeService = this;

        runtime = new RuntimeManager(this);
        logBuffer = new com.agy.log.LogRingBuffer();

        Log.i(TAG, "state paths: HOME=" + getFilesDir().getAbsolutePath()
                + " appData=" + runtime.getAppDataDir().getAbsolutePath()
                + " projects=" + runtime.getProjectsDir().getAbsolutePath()
                + " runtime=" + runtime.getRuntimeDir().getAbsolutePath());
        CoreRuntimeState.httpsPort = runtime.getHttpsPort();
        CoreRuntimeState.csrfToken = runtime.getCsrfToken();
        CoreRuntimeState.hubAuthSecret = runtime.getHubAuthSecret();
        CoreRuntimeState.restarting = false;
        CoreRuntimeState.lastError = null;
        CoreRuntimeState.serverUrl = null;

        startCorePipelineAsync();
        com.agy.ai.CloudCodeHybridProxy.setLocalModelLoader(
                new com.agy.ai.CloudCodeHybridProxy.LocalModelLoader() {
                    @Override
                    public boolean ensureLoaded(android.content.Context ctx, String modelId, int timeoutMs) {
                        return com.agy.ai.local.LocalLlmManager.ensureModelLoadedForRequest(ctx, modelId, timeoutMs);
                    }

                    @Override
                    public void beginRequest() {
                        com.agy.ai.local.LocalLlmManager.beginRequest();
                    }

                    @Override
                    public void endRequest() {
                        com.agy.ai.local.LocalLlmManager.endRequest();
                    }

                    @Override
                    public int getEffectiveContextTokens(String modelId) {
                        String loaded = com.agy.ai.local.LocalLlmManager.getLoadedModelId();
                        if (modelId == null || modelId.trim().isEmpty() || modelId.trim().equals(loaded)) {
                            return com.agy.ai.local.LocalLlmManager.getEffectiveContextSize();
                        }
                        return 0;
                    }
                });
    }

    /**
     * V4: runs the blocking half of startup (gateway bind + state publish, CDP bind, core
     * supervisor launch) off the main thread. The gateway is started first and awaited here,
     * not on the caller's thread, so {@code CoreEnvironment}/{@code AiModelManager
     * .resolveGatewayPort()} still never observes a stale port before the supervisor launches.
     */
    private void startCorePipelineAsync() {
        Thread starter = new Thread(new Runnable() {
            @Override
            public void run() {
                // The whole pipeline runs under lifecycleLock and cleanupCoreResources() does its
                // teardown under the same lock, so a Stop can never interleave between "publish
                // the field" and "start it". Worst case teardown waits out the gateway bind
                // (<= 2 s) on AgyStopThread — a background thread, never main.
                synchronized (lifecycleLock) {
                    try {
                        if (isShuttingDown()) {
                            return;
                        }
                        if (supervisor != null) {
                            // A retry raced another caller; a core is already running.
                            return;
                        }
                        // start() awaits loopback bind + atomic gateway.token/gateway.port publish
                        // (bounded timeout) so resolveGatewayPort() never reads a stale port.
                        com.agy.gateway.SystemGatewayServer gateway =
                                new com.agy.gateway.SystemGatewayServer(CoreServerService.this,
                                        logBuffer, com.agy.BuildConfig.GATEWAY_PORT);
                        gatewayServer = gateway;
                        gateway.start();
                        if (!gateway.isReady()) {
                            Log.w(TAG, "SystemGatewayServer not ready before supervisor start (port="
                                    + gateway.getPort() + ")");
                        } else {
                            Log.i(TAG, "SystemGatewayServer ready on 127.0.0.1:" + gateway.getPort());
                        }

                        com.agy.browser.AgentBrowserCdpRouter cdp =
                                new com.agy.browser.AgentBrowserCdpRouter(CoreServerService.this);
                        browserCdpRouter = cdp;
                        cdp.start();

                        OpenUrlWatcher watcher = new OpenUrlWatcher(CoreServerService.this);
                        watcher.start();
                        openUrlWatcher = watcher;

                        CoreProcessSupervisor sup = new CoreProcessSupervisor(CoreServerService.this,
                                runtime, watcher, logBuffer,
                                CoreServerService.this::onSupervisorTerminated);
                        supervisor = sup;
                        sup.start();
                    } catch (Throwable t) {
                        Log.w(TAG, "Core startup pipeline failed: " + t);
                        if (isShuttingDown()) {
                            cleanupCoreResources(false);
                        } else {
                            // Not a user-initiated stop. Release whatever this pipeline already
                            // bound (a half-started gateway would keep the port held while the UI
                            // says "failed"), then surface the failure.
                            releasePartialStartup();
                            CoreRuntimeState.lastError = "core startup failed: " + t;
                            ForegroundNotification.update(CoreServerService.this,
                                    "Core failed to start — open app to retry");
                        }
                        return;
                    }
                }
                // Deliberately outside lifecycleLock (pre-existing behaviour, not a regression):
                // the window where a Stop races this call is narrow and startBackgroundDaemon's
                // own worker re-checks destroyed/stoppingByUser after its 1.5 s settle delay.
                if (isShuttingDown()) {
                    return;
                }
                startBackgroundDaemon();
            }
        }, "AgyCoreStartup");
        starter.setDaemon(true);
        starter.start();
    }

    /**
     * Releases anything a failed startup pipeline had already bound, without marking the whole
     * service cleaned up (so a later retry or stop still runs a full teardown). Fields are
     * nulled so {@link #restartCore} can tell a retry is allowed.
     */
    private void releasePartialStartup() {
        synchronized (lifecycleLock) {
            if (supervisor != null) {
                supervisor.stop();
                supervisor = null;
            }
            if (browserCdpRouter != null) {
                browserCdpRouter.stop();
                browserCdpRouter = null;
            }
            if (gatewayServer != null) {
                gatewayServer.stop();
                gatewayServer = null;
            }
            if (openUrlWatcher != null) {
                openUrlWatcher.stop();
                openUrlWatcher = null;
            }
        }
    }

    /**
     * Retries a startup pipeline that failed earlier (supervisor never came up). Returns false if
     * the service is going away or a core is already running.
     */
    private boolean restartPipeline() {
        synchronized (lifecycleLock) {
            if (destroyed || stoppingByUser || cleanedUp.get()) {
                return false;
            }
            if (supervisor != null) {
                return false;
            }
            Log.i(TAG, "Retrying core startup pipeline after earlier failure");
            CoreRuntimeState.lastError = null;
            ForegroundNotification.update(this, "Core running");
            startCorePipelineAsync();
            return true;
        }
    }

    /** True once the service has begun shutting down, so late startup steps bail out. */
    private boolean isShuttingDown() {
        return destroyed || stoppingByUser || cleanedUp.get();
    }

    /**
     * Configures a child process so stdout/stderr are merged and routed to {@code /dev/null}
     * (API 24+ safe) when available, preventing a 64 KiB pipe buffer deadlock if the child
     * writes output nobody reads.
     */
    static boolean configureDetachedIo(ProcessBuilder pb) {
        pb.redirectErrorStream(true);
        File devNull = new File("/dev/null");
        if (devNull.exists()) {
            pb.redirectInput(ProcessBuilder.Redirect.from(devNull));
            pb.redirectOutput(ProcessBuilder.Redirect.to(devNull));
            return true;
        }
        return false;
    }

    /**
     * Starts a child process with deadlock-safe stdout/stderr handling and waits up to
     * {@code timeoutMs} milliseconds before destroying it forcibly.
     */
    static boolean runDaemonCommand(ProcessBuilder pb, long timeoutMs, String drainThreadName)
            throws IOException, InterruptedException {
        boolean redirectedToNull = configureDetachedIo(pb);
        final Process p = pb.start();
        Thread drainer = null;
        if (!redirectedToNull) {
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
            }
            drainer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (InputStream in = p.getInputStream()) {
                        StreamDrain.drain(in);
                    } catch (IOException ignored) {
                    }
                }
            }, drainThreadName);
            drainer.setDaemon(true);
            drainer.start();
        }
        boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!finished) {
            p.destroyForcibly();
        }
        if (drainer != null) {
            try {
                drainer.join(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return finished;
    }

    private void startBackgroundDaemon() {
        new Thread(() -> {
            try {
                // Give runtime environment a brief moment to stabilize
                Thread.sleep(1500);
                if (destroyed || stoppingByUser) {
                    return;
                }
                OverlaySync.SyncResult sync = OverlaySync.syncIfNeeded(this);
                boolean pendingRestart = OverlaySync.consumePendingDaemonRestart();
                if (sync.daemonUpdated || pendingRestart) {
                    Log.i(TAG, "agy-daemon binary refreshed; stopping previous daemon before relaunch");
                    stopBackgroundDaemon();
                }
                File daemonBin = new File(getFilesDir(), "usr/bin/agy-daemon");
                if (daemonBin.canExecute()) {
                    Log.i(TAG, "Starting autonomous background daemon...");
                    ProcessBuilder pb = new ProcessBuilder(daemonBin.getAbsolutePath(), "start");
                    pb.directory(getFilesDir());
                    pb.environment().put("PATH", getFilesDir().getAbsolutePath() + "/usr/bin:" + System.getenv("PATH"));
                    pb.environment().put("HOME", getFilesDir().getAbsolutePath());
                    if (!runDaemonCommand(pb, 5000L, "AgyDaemonStartDrain")) {
                        Log.w(TAG, "agy-daemon start timed out after 5000ms; destroying forcibly");
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to start agy-daemon: " + e.getMessage());
            }
        }, "AgyDaemonStarter").start();
    }

    private void stopBackgroundDaemon() {
        try {
            File daemonBin = new File(getFilesDir(), "usr/bin/agy-daemon");
            if (daemonBin.canExecute()) {
                Log.i(TAG, "Stopping autonomous background daemon...");
                ProcessBuilder pb = new ProcessBuilder(daemonBin.getAbsolutePath(), "stop");
                pb.directory(getFilesDir());
                pb.environment().put("PATH", getFilesDir().getAbsolutePath() + "/usr/bin:" + System.getenv("PATH"));
                pb.environment().put("HOME", getFilesDir().getAbsolutePath());
                if (!runDaemonCommand(pb, 1500L, "AgyDaemonStopDrain")) {
                    Log.w(TAG, "agy-daemon stop timed out after 1500ms; destroying forcibly");
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to stop agy-daemon: " + e.getMessage());
        }
    }

    private void onSupervisorTerminated() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed || stoppingByUser) {
                    return;
                }
                CoreRuntimeState.serverUrl = null;
                CoreRuntimeState.restarting = false;
                if (CoreRuntimeState.lastError == null) {
                    CoreRuntimeState.lastError = "core supervisor stopped unexpectedly";
                }
                if (wakeLock != null) {
                    wakeLock.releaseAll();
                }
                if (runtime != null) {
                    runtime.stopNetworkMonitor();
                }
                if (openUrlWatcher != null) {
                    openUrlWatcher.stop();
                }
                ForegroundNotification.update(CoreServerService.this,
                        "Core stopped — open app to retry");
            }
        });
    }

    /**
     * @param asyncLlmStop when true, {@code llama-server} teardown is dispatched to a background
     *                     thread and its handle kept in {@link #llamaStopThread}, so the caller
     *                     never blocks for the 3 s {@code waitFor} + {@code destroyForcibly}.
     *                     Used on the {@code onDestroy}/stop paths, where the watchdog may kill
     *                     the process mid-teardown.
     */
    private void cleanupCoreResources(boolean asyncLlmStop) {
        if (!cleanedUp.compareAndSet(false, true)) {
            return;
        }
        // Same lock the startup pipeline holds: guarantees we either run before it (it then sees
        // isShuttingDown and never spawns language_server) or after it (we see its fields and
        // stop them). No interleaving, hence no orphan core.
        // Reentrant by design: the startup worker's own catch block calls this while already
        // holding the monitor (Java monitors are reentrant), so that path cannot self-deadlock.
        // No other thread ever calls this from inside the lock.
        synchronized (lifecycleLock) {
            mainHandler.removeCallbacksAndMessages(null);
            if (gatewayServer != null) {
                gatewayServer.stop();
            }
            if (browserCdpRouter != null) {
                browserCdpRouter.stop();
            }
            if (asyncLlmStop) {
                llamaStopThread = startLocalLlmStop();
            } else {
                try {
                    com.agy.ai.local.LocalLlmManager.stopServer();
                } catch (Throwable ignored) {
                }
            }
            // Intentional stop: the watchdog must not treat the exit as a crash.
            if (supervisor != null) {
                supervisor.stop();
            }
        }
        if (openUrlWatcher != null) {
            openUrlWatcher.stop();
        }
        if (wakeLock != null) {
            wakeLock.shutdown();
        }
        if (runtime != null) {
            runtime.stopNetworkMonitor();
        }
        CoreRuntimeState.serverUrl = null;
        CoreRuntimeState.lastError = null;
        CoreRuntimeState.restarting = false;
    }

    /** Fire-and-forget {@code llama-server} teardown that never blocks the caller. */
    private static Thread startLocalLlmStop() {
        Thread stopper = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    com.agy.ai.local.LocalLlmManager.stopServer();
                } catch (Throwable ignored) {
                }
            }
        }, "AgyLlamaStop");
        stopper.setDaemon(true);
        stopper.start();
        return stopper;
    }

    /**
     * Waits (bounded) for the fire-and-forget {@code llama-server} teardown to finish. Only used
     * on paths that kill the process right afterwards, so {@code killProcess} cannot orphan it.
     * Never call this on the main thread.
     */
    private static void awaitLocalLlmStop(Thread stopper, long timeoutMs) {
        if (stopper == null) {
            return;
        }
        try {
            stopper.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void handleStopApp() {
        if (stoppingByUser) {
            return;
        }
        Log.i(TAG, "Stop App requested from status bar notification");
        stoppingByUser = true;
        destroyed = true;
        com.agy.ui.MainActivity.finishAndRemoveTaskSafely();
        ForegroundNotification.cancel(this);
        new Thread(() -> {
            // V5: core/llama/gateway teardown also runs here instead of on the main thread;
            // llama-server is stopped fire-and-forget so the ~3 s waitFor/destroyForcibly cannot
            // ANR the "Stop" action. Order of effects is unchanged (core stopped before exit).
            cleanupCoreResources(true);
            stopBackgroundDaemon();
            // The exit below kills this process 250 ms later, which would orphan a llama-server
            // still inside stopServerLocked's waitFor(3s) (+ SERVER_LOCK wait). Wait for that
            // teardown here, bounded, on this background thread instead of on main.
            awaitLocalLlmStop(llamaStopThread, LLAMA_STOP_JOIN_MS);
            mainHandler.post(() -> {
                ForegroundNotification.cancel(CoreServerService.this);
                stopSelf();
                scheduleProcessExit();
            });
        }, "AgyStopThread").start();
    }

    @Override
    public void onDestroy() {
        if (activeService == this) {
            activeService = null;
        }
        destroyed = true;
        ForegroundNotification.cancel(this);
        // V5: teardown runs on AgyStopThread (same thread handleStopApp uses) instead of the
        // main thread — stopBackgroundDaemon() alone can burn 1.5 s, which is what turned
        // "Stop" from the notification into an ANR and let the watchdog kill us mid-cleanup.
        // llama-server is stopped fire-and-forget so the supervisor teardown is not queued
        // behind its 3 s waitFor/destroyForcibly.
        final boolean alreadyStopping = stoppingByUser;
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (!alreadyStopping) {
                    stopBackgroundDaemon();
                }
                cleanupCoreResources(true);
                // Bounded wait so a kill right after onDestroy cannot orphan llama-server.
                awaitLocalLlmStop(llamaStopThread, LLAMA_STOP_JOIN_MS);
            }
        }, "AgyStopThread").start();
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP_APP.equals(action)) {
            handleStopApp();
            return START_NOT_STICKY;
        }
        if (ACTION_REPOST_NOTIFICATION.equals(action)) {
            if (!destroyed && !stoppingByUser) {
                ForegroundNotification.repostIfActive(this);
            }
            return START_STICKY;
        }
        if (!destroyed && !stoppingByUser) {
            ForegroundNotification.repostIfActive(this);
        }
        return START_STICKY;
    }

    /** Ensures the active "Core running" status bar notification is visible while the service runs. */
    public static void ensureNotificationVisible() {
        final CoreServerService svc = activeService;
        if (svc == null || svc.destroyed || svc.stoppingByUser) {
            return;
        }
        svc.mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!svc.destroyed && !svc.stoppingByUser) {
                    ForegroundNotification.ensureVisible(svc);
                }
            }
        });
    }

    public static com.agy.browser.AgentBrowserCdpRouter getBrowserCdpRouter() {
        CoreServerService svc = activeService;
        return svc != null ? svc.browserCdpRouter : null;
    }

    public static WakeLockHolder getWakeLockHolder() {
        CoreServerService svc = activeService;
        return (svc != null && !svc.destroyed) ? svc.wakeLock : null;
    }

    /** Acquires a bounded, reference-counted adaptive WakeLock/WifiLock lease. */
    public static void acquireWakeLease(String tag, long timeoutMs) {
        CoreServerService svc = activeService;
        WakeLockHolder wl = (svc != null && !svc.destroyed) ? svc.wakeLock : null;
        if (wl != null) {
            wl.acquireLease(tag, timeoutMs);
        }
    }

    /** Renews a rolling adaptive WakeLock/WifiLock lease without growing refCount. */
    public static void pulseWakeLease(String tag, long timeoutMs) {
        CoreServerService svc = activeService;
        WakeLockHolder wl = (svc != null && !svc.destroyed) ? svc.wakeLock : null;
        if (wl != null) {
            wl.pulseLease(tag, timeoutMs);
        }
    }

    /** Releases a previously acquired adaptive WakeLock/WifiLock lease. */
    public static void releaseWakeLease(String tag) {
        CoreServerService svc = activeService;
        WakeLockHolder wl = svc != null ? svc.wakeLock : null;
        if (wl != null) {
            wl.releaseLease(tag);
        }
    }

    /** True while any active non-foreground background lease (streaming, voice, daemon, etc.) is held. */
    public static boolean hasActiveBackgroundWork() {
        CoreServerService svc = activeService;
        WakeLockHolder wl = (svc != null && !svc.destroyed) ? svc.wakeLock : null;
        return wl != null && wl.hasActiveBackgroundWork();
    }

    /** True while an active AI/proxy/sidecar stream lease is currently held. */
    public static boolean hasActiveStreamingWork() {
        CoreServerService svc = activeService;
        WakeLockHolder wl = (svc != null && !svc.destroyed) ? svc.wakeLock : null;
        return wl != null && wl.hasActiveStreamingWork();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        com.agy.ai.local.LocalLlmManager.trimMemoryAsync(level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        com.agy.ai.local.LocalLlmManager.onLowMemoryAsync();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
