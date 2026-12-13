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
    public static final String ACTION_STOP_APP =
            com.agy.BuildConfig.APPLICATION_ID + ".action.STOP_APP";
    public static final String ACTION_REPOST_NOTIFICATION =
            com.agy.BuildConfig.APPLICATION_ID + ".action.REPOST_NOTIFICATION";

    private static volatile CoreServerService activeService;
    private static Handler processExitHandler;
    private static Runnable pendingProcessExit;

    private RuntimeManager runtime;
    private volatile WakeLockHolder wakeLock;
    private OpenUrlWatcher openUrlWatcher;
    private volatile CoreProcessSupervisor supervisor;
    private com.agy.log.LogRingBuffer logBuffer;
    private com.agy.gateway.SystemGatewayServer gatewayServer;
    private volatile com.agy.browser.AgentBrowserCdpRouter browserCdpRouter;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cleanedUp = new AtomicBoolean(false);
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
        gatewayServer = new com.agy.gateway.SystemGatewayServer(this, logBuffer, com.agy.BuildConfig.GATEWAY_PORT);
        // start() awaits loopback bind + atomic gateway.token/gateway.port publish (bounded timeout)
        // so CoreEnvironment/AiModelManager.resolveGatewayPort() never reads a stale port.
        gatewayServer.start();
        if (!gatewayServer.isReady()) {
            Log.w(TAG, "SystemGatewayServer not ready before supervisor start (port="
                    + gatewayServer.getPort() + ")");
        } else {
            Log.i(TAG, "SystemGatewayServer ready on 127.0.0.1:" + gatewayServer.getPort());
        }
        browserCdpRouter = new com.agy.browser.AgentBrowserCdpRouter(this);
        browserCdpRouter.start();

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

        ForegroundNotification.start(this, "Core running");

        openUrlWatcher = new OpenUrlWatcher(this);
        openUrlWatcher.start();

        supervisor = new CoreProcessSupervisor(this, runtime, openUrlWatcher, logBuffer,
                this::onSupervisorTerminated);
        supervisor.start();

        startBackgroundDaemon();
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

    private void cleanupCoreResources() {
        if (!cleanedUp.compareAndSet(false, true)) {
            return;
        }
        mainHandler.removeCallbacksAndMessages(null);
        if (gatewayServer != null) {
            gatewayServer.stop();
        }
        if (browserCdpRouter != null) {
            browserCdpRouter.stop();
        }
        try {
            com.agy.ai.local.LocalLlmManager.stopServer();
        } catch (Throwable ignored) {
        }
        // Intentional stop: the watchdog must not treat the exit as a crash.
        if (supervisor != null) {
            supervisor.stop();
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

    private void handleStopApp() {
        if (stoppingByUser) {
            return;
        }
        Log.i(TAG, "Stop App requested from status bar notification");
        stoppingByUser = true;
        destroyed = true;
        com.agy.ui.MainActivity.finishAndRemoveTaskSafely();
        ForegroundNotification.cancel(this);
        cleanupCoreResources();
        new Thread(() -> {
            stopBackgroundDaemon();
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
        if (!stoppingByUser) {
            stopBackgroundDaemon();
        }
        cleanupCoreResources();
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
