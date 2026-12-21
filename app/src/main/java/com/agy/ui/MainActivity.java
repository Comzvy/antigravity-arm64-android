package com.agy.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.List;

import com.agy.bridge.AndroidBridge;
import com.agy.core.CoreRuntimeState;
import com.agy.core.CoreServerService;
import com.agy.core.CoreServiceLauncher;
import com.agy.core.WakeLockHolder;
import com.agy.oauth.OAuthManager;
import com.agy.oauth.OAuthTokenStore;
import com.agy.runtime.RuntimeManager;
import com.agy.shell.ShizukuBridge;
import com.agy.theme.ThemeManager;
import com.agy.ui.lifecycle.AppLifecycle;
import com.agy.ui.lifecycle.BackNavigator;
import com.agy.ui.lifecycle.ThemeRefresher;
import com.agy.ui.splash.SplashController;
import com.agy.ui.webview.AgyWebChromeClient;
import com.agy.ui.webview.DesktopModePrefs;
import com.agy.ui.webview.WebViewHost;
import com.agy.ui.webview.WebViewLifecycle;
import com.agy.util.SensitiveDataRedactor;
import com.agy.util.ViewParams;

/**
 * Activity host: builds the WebView, starts CoreServerService, shows the
 * three-dot splash until the core UI has rendered, and wires theming/OAuth.
 * All logic lives in the helper classes; this only wires them and polls.
 */
public class MainActivity extends Activity
        implements WebViewHost.Listener, AgyWebChromeClient.FileChooserCallback {

    private static final String TAG = "MainActivity";
    private static final int REQUEST_STORAGE = 100;
    private static final int REQUEST_FILE_CHOOSER = 1002;
    public static final int REQUEST_RECORD_AUDIO = 9002;
    public static final int REQUEST_VOICE_RECOGNITION = 9003;
    public static final int REQUEST_WEBVIEW_AUDIO = 9004;
    public static final int REQUEST_POST_NOTIFICATIONS = 9005;
    public static final long PENDING_NOTIFICATION_TTL_MS = 60_000L;
    public static final int PENDING_NOTIFICATION_MAX_ATTEMPTS = 8;
    private static final long SPLASH_TIMEOUT_MS = 60000;
    private static final long POLL_STARTUP_INTERVAL_MS = 50;
    private static final long POLL_READY_INTERVAL_MS = 1000;

    public static volatile MainActivity activeActivity;
    private static volatile boolean foregroundActive = false;
    private static volatile boolean resumedActive = false;

    private ValueCallback<Uri[]> filePathCallback;
    private android.webkit.PermissionRequest pendingWebPermissionRequest;
    private Runnable pendingAudioGrantedCallback;
    private Runnable pendingAudioDeniedCallback;

    private ThemeManager themeManager;
    private OAuthManager oauthManager;
    private RuntimeManager runtimeManager;
    private ShizukuBridge shizukuBridge;
    private AndroidBridge androidBridge;
    private WebViewHost webViewHost;
    private SplashController splash;
    private FrameLayout rootLayout;
    private volatile com.agy.remote.RemoteSessionHost remoteSessionHost;
    private volatile boolean remoteDesktopShowing = false;
    private volatile boolean awaitingNotificationSettingsResult = false;

    private boolean appLoaded = false;
    private boolean activityStarted = false;
    private volatile boolean activityResumed = false;
    private volatile String pendingNotificationTag = null;
    private volatile String pendingNotificationCascadeId = null;
    private volatile long pendingNotificationCapturedAtMs = 0L;
    private volatile int pendingNotificationAttempts = 0;
    private boolean webViewTimersSuspended = false;
    private final Object voiceStateLock = new Object();
    private volatile boolean voiceModeActive = false;
    private volatile long voiceModeExpiresAtMs = 0L;
    private boolean voiceSttActive = false;
    private long voiceSttExpiresAtMs = 0L;
    private boolean voiceTtsActive = false;
    private long voiceTtsExpiresAtMs = 0L;
    private int voiceTranscribeCount = 0;
    private long voiceTranscribeExpiresAtMs = 0L;
    private int loadedGeneration = -1;
    private long splashDeadline;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable splashWatchdog = new Runnable() {
        @Override
        public void run() {
            if (appLoaded && CoreRuntimeState.serverUrl != null
                    && !CoreRuntimeState.restarting
                    && splash != null && !splash.isFatalShown()) {
                Log.w(TAG, "watchdog: auto-dismissing splash after timeout");
                dismissSplash();
            }
        }
    };

    /**
     * Runs for the whole activity life: it drives the splash, loads the app on
     * ready, and keeps watching for a post-ready core death.
     */
    private final Runnable pollServer = new Runnable() {
        @Override
        public void run() {
            watchCore();
            if (activityResumed) {
                boolean fast = !appLoaded || CoreRuntimeState.restarting || CoreRuntimeState.serverUrl == null;
                handler.postDelayed(this, fast
                        ? POLL_STARTUP_INTERVAL_MS : POLL_READY_INTERVAL_MS);
            }
        }
    };

    private void watchCore() {
        String error = CoreRuntimeState.lastError;
        if (error != null) {
            if (CoreRuntimeState.restarting) {
                splash.showTransient(error);
            } else {
                splash.showFatalError(error);
            }
            return;
        }
        if (CoreRuntimeState.serverUrl != null && webViewHost != null) {
            splashDeadline = WakeLockHolder.monotonicNowMs() + SPLASH_TIMEOUT_MS;
            int generation = CoreRuntimeState.readyGeneration;
            if (!appLoaded || generation != loadedGeneration) {
                appLoaded = true;
                loadedGeneration = generation;
                splash.clearFatal();
                if (generation > 1) {
                    splash.showLoading();
                }
                handler.removeCallbacks(splashWatchdog);
                webViewHost.loadApp();
                handler.postDelayed(splashWatchdog, 10000);
            }
            return;
        }
        if (appLoaded && CoreRuntimeState.restarting && splash != null && !splash.isFatalShown()) {
            splash.showLoading();
        }
        if (CoreRuntimeState.serverUrl == null && splash != null && !splash.isFatalShown()
                && WakeLockHolder.monotonicNowMs() > splashDeadline) {
            splash.showFatalError("core did not start within " + (SPLASH_TIMEOUT_MS / 1000) + "s");
        }
    }

    /** Shows the loading splash and switches to fast polling during an intentional core restart. */
    public static void notifyCoreRestarting() {
        final MainActivity act = activeActivity;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    act.handler.removeCallbacks(act.splashWatchdog);
                    act.splashDeadline = WakeLockHolder.monotonicNowMs() + SPLASH_TIMEOUT_MS;
                    if (act.splash != null && !act.splash.isFatalShown()) {
                        act.splash.showLoading();
                    }
                    if (act.activityResumed) {
                        act.handler.removeCallbacks(act.pollServer);
                        act.handler.postDelayed(act.pollServer, POLL_STARTUP_INTERVAL_MS);
                    }
                }
            });
        }
    }

    public static void finishAndRemoveTaskSafely() {
        final MainActivity act = activeActivity;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        act.finishAndRemoveTask();
                    } catch (Throwable ignored) {
                        try {
                            act.finishAffinity();
                        } catch (Throwable ignored2) {
                        }
                    }
                }
            });
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        com.agy.core.CoreServerService.cancelPendingProcessExit();
        activeActivity = this;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);

        themeManager = new ThemeManager(this);
        themeManager.applyToActivity(this);


        oauthManager = new OAuthManager();
        runtimeManager = new RuntimeManager(this);
        shizukuBridge = new ShizukuBridge(this);
        androidBridge = new AndroidBridge(this, runtimeManager, shizukuBridge, themeManager);
        androidBridge.setActivity(this);
        webViewHost = new WebViewHost(this, themeManager, oauthManager, androidBridge, this);
        webViewHost.setListener(this);

        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(themeManager.getBackgroundColor());
        setContentView(rootLayout);

        rootLayout.addView(webViewHost.getWebView(), ViewParams.full());

        remoteSessionHost = new com.agy.remote.RemoteSessionHost(
                this, themeManager, oauthManager, androidBridge, this);
        remoteSessionHost.attachTo(rootLayout);

        splash = new SplashController(this, themeManager, rootLayout);
        splash.setRetryListener(this::retryCore);
        rootLayout.addView(splash.view(), ViewParams.full());
        splash.loadInitial();

        splash.installExitAnimation(this);

        splashDeadline = WakeLockHolder.monotonicNowMs() + SPLASH_TIMEOUT_MS;
        captureNotificationIntent(getIntent());
        requestStoragePermissions();
        com.agy.update.AppUpdateManager.onAppStartup(this);

        startCoreService();
    }

    private void startCoreService() {
        try {
            CoreServiceLauncher.start(this);
        } catch (Exception e) {
            showFatalError("cannot start core service: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** Keep the splash visible and replace it with a readable failure message. */
    public void showFatalError(String message) {
        splash.showFatalError(message);
    }

    /** Retry re-runs install + start: stop the service, then start it again. */
    private void retryCore() {
        splash.clearFatal();
        appLoaded = false;
        loadedGeneration = -1;
        splashDeadline = WakeLockHolder.monotonicNowMs() + SPLASH_TIMEOUT_MS;
        splash.showLoading();
        CoreServiceLauncher.stop(this);
        try {
            java.io.File marker = new java.io.File(runtimeManager.getRuntimeDir(), com.agy.runtime.RuntimePaths.RUNTIME_MARKER);
            if (marker.exists()) {
                marker.delete();
            }
        } catch (Exception ignored) {
        }
        handler.postDelayed(this::startCoreService, 400);
    }

    /**
     * Page load finished, but the Web UI has NOT necessarily painted yet (the
     * app bundle is large), so the splash is NOT dismissed here. Dismissal is
     * driven by web/patches/startup_ready.js -> AndroidBridge.onUiReady().
     */
    @Override
    public void onPageFinished(String url) {
        Log.i(TAG, "onPageFinished " + SensitiveDataRedactor.safeUrl(url));
        syncRemoteDesktopShowingOnUiThread();
        notifyHostForegroundState(isLocalWorkspaceForegroundInternal());
        dispatchPendingNotificationClick();
    }

    /** Idempotent; called by AndroidBridge.onUiReady() on the main thread. */
    public void dismissSplash() {
        handler.removeCallbacks(splashWatchdog);
        Log.i(TAG, "dismissSplash: fading out splashView (280ms)");
        splash.dismiss();
        dispatchPendingNotificationClick();
    }

    public WebView getWebView() {
        return webViewHost != null ? webViewHost.getWebView() : null;
    }

    /** Exact loopback HTTPS port of the trusted local core WebView origin. */
    public int getTrustedCorePort() {
        if (androidBridge != null) {
            return androidBridge.getEnginePort();
        }
        if (runtimeManager != null) {
            return runtimeManager.getHttpsPort();
        }
        return com.agy.runtime.RuntimeConfig.httpsPort(this);
    }

    /** Bound loopback HTTP port of the Remote Desktop relay WebView while running, else -1. */
    public int getActiveRemoteRelayPort() {
        return remoteSessionHost != null ? remoteSessionHost.getActiveRelayPort() : -1;
    }

    public void openRemoteDesktopSession(final String urlOrUuid, final String name) {
        com.agy.remote.RemoteSessionHost host = remoteSessionHost;
        if (host != null) {
            remoteDesktopShowing = true;
            notifyHostForegroundState(false);
            CoreServerService.pulseWakeLease(
                    WakeLockHolder.LEASE_REMOTE_DESKTOP,
                    WakeLockHolder.REMOTE_DESKTOP_LEASE_TIMEOUT_MS);
            host.connectDesktop(urlOrUuid, name);
        }
    }

    public void switchToLocalWorkspace() {
        remoteDesktopShowing = false;
        com.agy.remote.RemoteSessionHost host = remoteSessionHost;
        if (host != null) {
            host.switchToLocal();
            notifyHostForegroundState(activityResumed);
        }
    }

    public void closeRemoteDesktopSession() {
        remoteDesktopShowing = false;
        CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_REMOTE_DESKTOP);
        com.agy.remote.RemoteSessionHost host = remoteSessionHost;
        if (host != null) {
            host.disconnectDesktop();
            notifyHostForegroundState(activityResumed);
        }
    }

    /** Tracks active Voice Mode (manual compatibility hook). */
    public void setVoiceModeActive(boolean active) {
        long now = WakeLockHolder.monotonicNowMs();
        synchronized (voiceStateLock) {
            this.voiceModeActive = active;
            this.voiceModeExpiresAtMs = active ? now + WakeLockHolder.VOICE_LEASE_TIMEOUT_MS : 0L;
        }
        syncVoiceWindowAndIdleState();
    }

    /** Tracks Speech-to-Text activity independently from TTS/transcribe leases. */
    public void setVoiceSttActive(boolean active) {
        long now = WakeLockHolder.monotonicNowMs();
        synchronized (voiceStateLock) {
            this.voiceSttActive = active;
            this.voiceSttExpiresAtMs = active ? now + WakeLockHolder.VOICE_LEASE_TIMEOUT_MS : 0L;
        }
        if (active) {
            CoreServerService.pulseWakeLease(
                    WakeLockHolder.LEASE_VOICE_STT,
                    WakeLockHolder.VOICE_LEASE_TIMEOUT_MS);
        } else {
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_VOICE_STT);
        }
        syncVoiceWindowAndIdleState();
    }

    /** Tracks Text-to-Speech activity independently from STT/transcribe leases. */
    public void setVoiceTtsActive(boolean active) {
        long now = WakeLockHolder.monotonicNowMs();
        synchronized (voiceStateLock) {
            this.voiceTtsActive = active;
            this.voiceTtsExpiresAtMs = active ? now + WakeLockHolder.VOICE_LEASE_TIMEOUT_MS : 0L;
        }
        if (active) {
            CoreServerService.pulseWakeLease(
                    WakeLockHolder.LEASE_VOICE_TTS,
                    WakeLockHolder.VOICE_LEASE_TIMEOUT_MS);
        } else {
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_VOICE_TTS);
        }
        syncVoiceWindowAndIdleState();
    }

    /** Tracks cloud audio transcription requests independently from STT/TTS leases. */
    public void beginVoiceTranscribe() {
        long now = WakeLockHolder.monotonicNowMs();
        synchronized (voiceStateLock) {
            voiceTranscribeCount++;
            voiceTranscribeExpiresAtMs = now + WakeLockHolder.VOICE_LEASE_TIMEOUT_MS;
        }
        CoreServerService.acquireWakeLease(
                WakeLockHolder.LEASE_VOICE_TRANSCRIBE,
                WakeLockHolder.VOICE_LEASE_TIMEOUT_MS);
        syncVoiceWindowAndIdleState();
    }

    public void endVoiceTranscribe() {
        synchronized (voiceStateLock) {
            if (voiceTranscribeCount > 0) {
                voiceTranscribeCount--;
            }
            if (voiceTranscribeCount == 0) {
                voiceTranscribeExpiresAtMs = 0L;
            }
        }
        CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_VOICE_TRANSCRIBE);
        syncVoiceWindowAndIdleState();
    }

    public static void onVoiceSttEnded() {
        CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_VOICE_STT);
        MainActivity act = activeActivity;
        if (act != null) {
            act.setVoiceSttActive(false);
        }
    }

    public static void onVoiceTtsEnded() {
        CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_VOICE_TTS);
        MainActivity act = activeActivity;
        if (act != null) {
            act.setVoiceTtsActive(false);
        }
    }

    private void syncVoiceWindowAndIdleState() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                boolean activeNow = isVoiceModeActive();
                if (activeNow && activityResumed) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
                if (!activeNow && !activityStarted) {
                    maybeSuspendIdleWebView();
                }
            }
        });
    }

    public boolean isVoiceModeActive() {
        long now = WakeLockHolder.monotonicNowMs();
        synchronized (voiceStateLock) {
            boolean stt = voiceSttActive && now < voiceSttExpiresAtMs;
            if (!stt) {
                voiceSttActive = false;
                voiceSttExpiresAtMs = 0L;
            }
            boolean tts = voiceTtsActive && now < voiceTtsExpiresAtMs;
            if (!tts) {
                voiceTtsActive = false;
                voiceTtsExpiresAtMs = 0L;
            }
            boolean tr = voiceTranscribeCount > 0 && now < voiceTranscribeExpiresAtMs;
            if (!tr && voiceTranscribeCount > 0) {
                voiceTranscribeCount = 0;
                voiceTranscribeExpiresAtMs = 0L;
            }
            boolean manual = voiceModeActive && now < voiceModeExpiresAtMs;
            if (!manual) {
                voiceModeActive = false;
                voiceModeExpiresAtMs = 0L;
            }
            return stt || tts || tr || manual;
        }
    }

    /** Returns the live activity class (e.g. LauncherDarkActivity / LauncherLightActivity) if active. */
    public static Class<?> getActiveLauncherClass() {
        MainActivity act = activeActivity;
        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
            return act.getClass();
        }
        return null;
    }

    /** True while MainActivity is started in the foreground (used by CoreServerService on cold bind). */
    public static boolean isForegroundActive() {
        return foregroundActive;
    }

    /**
     * True only while MainActivity is resumed and the local Android WebView workspace
     * (not the Remote Desktop overlay) is actively visible to the user.
     */
    public static boolean isLocalWorkspaceForeground() {
        MainActivity act = activeActivity;
        if (!resumedActive || act == null) {
            return false;
        }
        return act.isLocalWorkspaceForegroundInternal();
    }

    private void syncRemoteDesktopShowingOnUiThread() {
        com.agy.remote.RemoteSessionHost host = remoteSessionHost;
        remoteDesktopShowing = host != null && host.isShowing();
    }

    private boolean isLocalWorkspaceForegroundInternal() {
        if (!activityResumed || isFinishing() || isDestroyed()) {
            return false;
        }
        com.agy.remote.RemoteSessionHost host = remoteSessionHost;
        if (host == null) {
            return true;
        }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                boolean showing = host.isShowing();
                remoteDesktopShowing = showing;
                return !showing;
            }
            return !remoteDesktopShowing;
        } catch (Throwable ignored) {
            return !remoteDesktopShowing;
        }
    }

    private void notifyHostForegroundState(final boolean foreground) {
        final WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (wv == null) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    String state = foreground ? "true" : "false";
                    wv.evaluateJavascript(
                            "(function(){try{window.__AG_HOST_FOREGROUND__=" + state
                                    + ";if(window.__agAgentNotifications&&typeof window.__agAgentNotifications.setHostForeground==='function'){"
                                    + "window.__agAgentNotifications.setHostForeground(" + state + ");}}catch(e){}})();",
                            null);
                } catch (Throwable ignored) {
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            runOnUiThread(task);
        }
    }

    /** Pure-Java TTL + attempt-cap check for pending notification tap dispatches. */
    public static boolean isPendingNotificationExpired(long capturedAtMs, long nowMs, int attempts) {
        if (attempts >= PENDING_NOTIFICATION_MAX_ATTEMPTS) {
            return true;
        }
        if (capturedAtMs <= 0L) {
            return true;
        }
        long age = nowMs - capturedAtMs;
        return age < 0L || age > PENDING_NOTIFICATION_TTL_MS;
    }

    private void clearPendingNotificationClick() {
        pendingNotificationTag = null;
        pendingNotificationCascadeId = null;
        pendingNotificationCapturedAtMs = 0L;
        pendingNotificationAttempts = 0;
    }

    private void captureNotificationIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        String rawCascadeId = intent.getStringExtra(
                com.agy.core.AgentNotificationManager.EXTRA_AGENT_CASCADE_ID);
        String rawTag = intent.getStringExtra(
                com.agy.core.AgentNotificationManager.EXTRA_AGENT_NOTIFICATION_TAG);
        String authToken = intent.getStringExtra(
                com.agy.core.AgentNotificationManager.EXTRA_AGENT_NOTIFICATION_AUTH_TOKEN);
        boolean isAgentNotif = com.agy.core.AgentNotificationManager.ACTION_OPEN_AGENT_NOTIFICATION
                .equals(action)
                || (rawCascadeId != null && !rawCascadeId.trim().isEmpty())
                || (rawTag != null && !rawTag.trim().isEmpty());
        try {
            intent.removeExtra(com.agy.core.AgentNotificationManager.EXTRA_AGENT_CASCADE_ID);
            intent.removeExtra(com.agy.core.AgentNotificationManager.EXTRA_AGENT_NOTIFICATION_TAG);
            intent.removeExtra(com.agy.core.AgentNotificationManager.EXTRA_AGENT_NOTIFICATION_AUTH_TOKEN);
        } catch (Throwable ignored) {
        }
        if (!isAgentNotif) {
            return;
        }
        if (!com.agy.core.AgentNotificationManager.isVerifiedNotificationIntent(
                authToken, action, rawTag, rawCascadeId)) {
            Log.w(TAG, "Rejected unverified external agent notification intent");
            return;
        }
        String safeCascadeId = com.agy.core.AgentNotificationManager.sanitizeCascadeId(rawCascadeId);
        String safeTag = com.agy.core.AgentNotificationManager.sanitizeTag(rawTag, safeCascadeId);
        if (safeCascadeId.isEmpty() && safeTag.isEmpty()) {
            return;
        }
        pendingNotificationTag = safeTag;
        pendingNotificationCascadeId = safeCascadeId;
        pendingNotificationCapturedAtMs = WakeLockHolder.monotonicNowMs();
        pendingNotificationAttempts = 0;
        com.agy.remote.RemoteSessionHost host = remoteSessionHost;
        if (host != null && host.isShowing()) {
            switchToLocalWorkspace();
        }
        dispatchPendingNotificationClick();
    }

    private void dispatchPendingNotificationClick() {
        final String tag = pendingNotificationTag;
        final String cascadeId = pendingNotificationCascadeId;
        if ((tag == null || tag.isEmpty()) && (cascadeId == null || cascadeId.isEmpty())) {
            return;
        }
        if (isPendingNotificationExpired(
                pendingNotificationCapturedAtMs,
                WakeLockHolder.monotonicNowMs(),
                pendingNotificationAttempts)) {
            clearPendingNotificationClick();
            return;
        }
        if (!appLoaded || webViewHost == null || webViewHost.getWebView() == null) {
            return;
        }
        final int attempt = ++pendingNotificationAttempts;
        final WebView wv = webViewHost.getWebView();
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    String safeTagArg = org.json.JSONObject.quote(tag != null ? tag : "");
                    String safeCascadeArg = org.json.JSONObject.quote(cascadeId != null ? cascadeId : "");
                    String js = "(function(){try{if(typeof window.__onAgNotificationClick==='function'){"
                            + "return window.__onAgNotificationClick(" + safeTagArg + "," + safeCascadeArg + ")?'ok':'retry';"
                            + "}}catch(e){}return 'missing';})();";
                    wv.evaluateJavascript(js, new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            if ("\"ok\"".equals(value) || attempt >= PENDING_NOTIFICATION_MAX_ATTEMPTS) {
                                if ((tag == null ? pendingNotificationTag == null : tag.equals(pendingNotificationTag))
                                        && (cascadeId == null ? pendingNotificationCascadeId == null : cascadeId.equals(pendingNotificationCascadeId))) {
                                    clearPendingNotificationClick();
                                }
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /**
     * Ensures notification channels exist, then requests notification permission via
     * runtime prompt (targetSdk >= 33) or App Notification Settings fallback (targetSdk < 33).
     */
    public void requestPostNotificationsPermission() {
        com.agy.core.AgentNotificationManager.ensureChannelsForContext(this);
        if (com.agy.core.AgentNotificationManager.hasNotificationPermission(this)) {
            awaitingNotificationSettingsResult = false;
            deliverNotificationPermissionResult(true);
            return;
        }
        int targetSdk = com.agy.core.AgentNotificationManager.resolveTargetSdkVersion(this);
        com.agy.core.AgentNotificationManager.PermissionRequestStrategy strategy =
                com.agy.core.AgentNotificationManager.resolvePermissionRequestStrategy(
                        Build.VERSION.SDK_INT, targetSdk, false);
        if (strategy == com.agy.core.AgentNotificationManager.PermissionRequestStrategy.RUNTIME_PROMPT) {
            try {
                requestPermissions(
                        new String[]{com.agy.core.AgentNotificationManager.PERMISSION_POST_NOTIFICATIONS},
                        REQUEST_POST_NOTIFICATIONS);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "requestPostNotificationsPermission failed: " + t.getMessage());
            }
        } else if (strategy == com.agy.core.AgentNotificationManager.PermissionRequestStrategy.OPEN_APP_SETTINGS) {
            try {
                awaitingNotificationSettingsResult = true;
                startActivity(com.agy.core.AgentNotificationManager.buildAppNotificationSettingsIntent(this));
                return;
            } catch (Throwable t) {
                Log.w(TAG, "ACTION_APP_NOTIFICATION_SETTINGS failed, trying app details: " + t.getMessage());
                try {
                    awaitingNotificationSettingsResult = true;
                    startActivity(com.agy.core.AgentNotificationManager.buildAppDetailsSettingsIntent(this));
                    return;
                } catch (Throwable t2) {
                    awaitingNotificationSettingsResult = false;
                    Log.w(TAG, "App notification settings fallback failed: " + t2.getMessage());
                }
            }
        }
        awaitingNotificationSettingsResult = false;
        deliverNotificationPermissionResult(false);
    }

    private void deliverNotificationPermissionResult(final boolean granted) {
        final WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (wv == null) {
            return;
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    wv.evaluateJavascript(
                            "window.__onAgNotificationPermissionResult && window.__onAgNotificationPermissionResult("
                                    + (granted ? "true" : "false") + ");",
                            null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** Called by CoreServerService when background AI/proxy streams finish so idle WebView timers pause. */
    public static void onBackgroundStreamingIdle() {
        final MainActivity act = activeActivity;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    act.maybeSuspendIdleWebView();
                }
            });
        }
    }

    private void maybeSuspendIdleWebView() {
        if (activityStarted || webViewTimersSuspended || webViewHost == null) {
            return;
        }
        boolean hasVoice = isVoiceModeActive();
        boolean hasStream = CoreServerService.hasActiveStreamingWork();
        boolean hasRemote = remoteSessionHost != null && remoteSessionHost.isDesktopConnected();
        boolean hasPendingPerm = pendingWebPermissionRequest != null
                || pendingAudioGrantedCallback != null;
        if (WebViewLifecycle.shouldPauseTimers(hasVoice, hasStream, hasRemote, hasPendingPerm)) {
            webViewTimersSuspended = true;
            AppLifecycle.suspendIdle(webViewHost.getWebView());
        }
    }

    public String getRemoteWorkspaceStateJson() {
        return remoteSessionHost != null
                ? remoteSessionHost.getWorkspaceStateJson()
                : "{\"ok\":true,\"activeWorkspace\":\"local\",\"connected\":false,\"uuid\":\"\",\"name\":\"\"}";
    }

    public void fetchRemoteInstancesAsync(final String requestId) {
        if (remoteSessionHost != null) {
            remoteSessionHost.fetchInstancesAsync(requestId, false);
        }
    }

    public boolean isDesktopMode() {
        return webViewHost != null ? webViewHost.isDesktopMode() : DesktopModePrefs.isDesktopMode(this);
    }

    public void setDesktopMode(boolean enabled) {
        if (webViewHost != null) {
            webViewHost.setDesktopMode(enabled);
        } else {
            DesktopModePrefs.setDesktopMode(this, enabled);
        }
        if (remoteSessionHost != null) {
            remoteSessionHost.setDesktopMode(enabled);
        }
    }

    @Override
    protected void onDestroy() {
        activityStarted = false;
        activityResumed = false;
        remoteDesktopShowing = false;
        awaitingNotificationSettingsResult = false;
        clearPendingNotificationClick();
        synchronized (voiceStateLock) {
            voiceModeActive = false;
            voiceModeExpiresAtMs = 0L;
            voiceSttActive = false;
            voiceSttExpiresAtMs = 0L;
            voiceTtsActive = false;
            voiceTtsExpiresAtMs = 0L;
            voiceTranscribeCount = 0;
            voiceTranscribeExpiresAtMs = 0L;
        }
        if (activeActivity == this) {
            resumedActive = false;
            foregroundActive = false;
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_FOREGROUND);
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_VOICE);
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_VOICE_STT);
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_VOICE_TTS);
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_VOICE_TRANSCRIBE);
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_REMOTE_DESKTOP);
            com.agy.voice.VoiceBridge.shutdown();
            activeActivity = null;
        }
        AppLifecycle.destroy(handler);
        if (androidBridge != null) {
            androidBridge.resetTerminalContext();
            androidBridge.setActivity(null);
        }
        if (splash != null) {
            splash.destroy();
            splash = null;
        }
        if (remoteSessionHost != null) {
            remoteSessionHost.destroy();
            remoteSessionHost = null;
        }
        if (rootLayout != null) {
            rootLayout.removeAllViews();
        }
        if (webViewHost != null) {
            WebView wv = webViewHost.getWebView();
            if (wv != null) {
                try {
                    wv.stopLoading();
                    wv.setWebChromeClient(null);
                    wv.setWebViewClient(null);
                    wv.setDownloadListener(null);
                    wv.destroy();
                } catch (Exception e) {
                    Log.w(TAG, "error destroying webView", e);
                }
            }
        }
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        AppLifecycle.trimMemory(level, handler, webViewHost);
        if (remoteSessionHost != null) {
            remoteSessionHost.onTrimMemory(level);
        }
        com.agy.ai.local.LocalLlmManager.trimMemoryAsync(level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        com.agy.ai.local.LocalLlmManager.onLowMemoryAsync();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        captureNotificationIntent(intent);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshTheme();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && themeManager != null) {
            themeManager.applyToActivity(this);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        foregroundActive = true;
        CoreServerService.pulseWakeLease(
                WakeLockHolder.LEASE_FOREGROUND,
                WakeLockHolder.FOREGROUND_LEASE_TIMEOUT_MS);
        CoreServerService.ensureNotificationVisible();
        syncRemoteDesktopShowingOnUiThread();
        if (webViewTimersSuspended && webViewHost != null) {
            webViewTimersSuspended = false;
            if (remoteSessionHost == null || !remoteSessionHost.isShowing()) {
                AppLifecycle.resume(webViewHost.getWebView());
            } else {
                AppLifecycle.resumeTimersOnly(webViewHost.getWebView());
            }
        }
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        resumedActive = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        handler.removeCallbacks(pollServer);
        notifyHostForegroundState(false);
        if (webViewHost != null) {
            AppLifecycle.pause(webViewHost.getWebView());
        }
        if (remoteSessionHost != null) {
            remoteSessionHost.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        activityStarted = false;
        resumedActive = false;
        foregroundActive = false;
        notifyHostForegroundState(false);
        CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_FOREGROUND);
        maybeSuspendIdleWebView();
        com.agy.theme.LauncherIconSwitcher.onAppBackgrounded(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityStarted = true;
        activityResumed = true;
        resumedActive = true;
        foregroundActive = true;
        webViewTimersSuspended = false;
        activeActivity = this;
        CoreServerService.pulseWakeLease(
                WakeLockHolder.LEASE_FOREGROUND,
                WakeLockHolder.FOREGROUND_LEASE_TIMEOUT_MS);
        CoreServerService.ensureNotificationVisible();
        if (isVoiceModeActive()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        com.agy.oauth.GoogleAccountManager.syncActiveTokenFromDisk(this);
        com.agy.update.AppUpdateManager.onHostResumed(this);
        syncRemoteDesktopShowingOnUiThread();
        if (webViewHost != null) {
            if (!remoteDesktopShowing) {
                AppLifecycle.resume(webViewHost.getWebView());
            } else {
                AppLifecycle.resumeTimersOnly(webViewHost.getWebView());
            }
        }
        if (awaitingNotificationSettingsResult) {
            awaitingNotificationSettingsResult = false;
            deliverNotificationPermissionResult(
                    com.agy.core.AgentNotificationManager.hasNotificationPermission(this));
        }
        notifyHostForegroundState(isLocalWorkspaceForegroundInternal());
        dispatchPendingNotificationClick();
        if (remoteSessionHost != null) {
            remoteSessionHost.onResume();
        }
        refreshTheme();
        handler.removeCallbacks(pollServer);
        handler.post(pollServer);
        // Doze ignores the core wake lock and drops network on a locked screen
        // unless the app is exempt; ask once storage access is settled so the
        // two system dialogs never stack.
        if (isStoragePermissionSettled()) {
            com.agy.core.BatteryOptimization.requestIfNeeded(this);
        }
    }

    private boolean isStoragePermissionSettled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                return android.os.Environment.isExternalStorageManager();
            } catch (Exception e) {
                return true;
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void refreshTheme() {
        ThemeRefresher.refresh(this, themeManager, rootLayout, splash, webViewHost);
        if (remoteSessionHost != null) {
            remoteSessionHost.applyTheme(themeManager);
        }
        if (themeManager != null) {
            com.agy.theme.LauncherIconSwitcher.scheduleSwitch(themeManager.isDark());
        }
        if (webViewHost != null && webViewHost.getWebView() != null) {
            String resolved = themeManager != null ? themeManager.getTheme() : "light";
            String system = themeManager != null ? themeManager.getSystemTheme() : "light";
            // __agOnSystemThemeChanged (boot/theme-bootstrap.js) fires a
            // prefers-color-scheme "change" so a Web UI in "system" mode
            // re-themes, then re-syncs the painted theme back to native.
            webViewHost.getWebView().evaluateJavascript(
                    "window.__AG_RESOLVED_THEME__='" + resolved + "';"
                            + "window.__AG_SYSTEM_THEME__='" + system + "';"
                            + " window.__agOnSystemThemeChanged && window.__agOnSystemThemeChanged();", null);
        }
    }

    @Override
    public void onBackPressed() {
        if (remoteSessionHost != null && remoteSessionHost.onBackPressed()) {
            return;
        }
        WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (!BackNavigator.handle(this, wv, new Runnable() {
            @Override
            public void run() {
                moveTaskToBack(true);
            }
        })) {
            super.onBackPressed();
        }
    }

    private void requestStoragePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (!android.os.Environment.isExternalStorageManager()) {
                    Intent intent = new Intent(
                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                }
            } catch (Exception e) {
                try {
                    startActivity(new Intent(
                            android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception ignored) {
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, REQUEST_STORAGE);
            }
        }
    }

    @Override
    public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback,
                                      WebChromeClient.FileChooserParams fileChooserParams) {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        this.filePathCallback = callback;

        Intent chooserIntent = null;

        // 1. Try standard intent built by Chromium WebChromeClient
        if (fileChooserParams != null) {
            try {
                Intent defaultIntent = fileChooserParams.createIntent();
                if (defaultIntent != null) {
                    chooserIntent = Intent.createChooser(defaultIntent, "Select Media / Files");
                }
            } catch (Throwable t) {
                Log.w(TAG, "fileChooserParams.createIntent failed: " + t.getMessage());
            }
        }

        // 2. Fallback to universal ACTION_GET_CONTENT chooser (supports Gallery, Photos, Files)
        if (chooserIntent == null) {
            Intent contentIntent = new Intent(Intent.ACTION_GET_CONTENT);
            contentIntent.addCategory(Intent.CATEGORY_OPENABLE);
            contentIntent.setType("*/*");
            if (fileChooserParams != null) {
                String[] acceptTypes = fileChooserParams.getAcceptTypes();
                if (acceptTypes != null && acceptTypes.length > 0) {
                    List<String> validMimes = new ArrayList<>();
                    for (String type : acceptTypes) {
                        if (type != null && type.contains("/")) {
                            validMimes.add(type.trim());
                        }
                    }
                    if (!validMimes.isEmpty()) {
                        contentIntent.putExtra(Intent.EXTRA_MIME_TYPES, validMimes.toArray(new String[0]));
                    }
                }
                if (fileChooserParams.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                    contentIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
            }
            chooserIntent = Intent.createChooser(contentIntent, "Select Media / Files");
        }

        try {
            startActivityForResult(chooserIntent, REQUEST_FILE_CHOOSER);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "Chooser failed, fallback to plain GET_CONTENT: " + e.getMessage());
            try {
                Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                fallback.addCategory(Intent.CATEGORY_OPENABLE);
                fallback.setType("*/*");
                if (fileChooserParams != null
                        && fileChooserParams.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                    fallback.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                startActivityForResult(fallback, REQUEST_FILE_CHOOSER);
                return true;
            } catch (Throwable ex) {
                Log.e(TAG, "Cannot launch file chooser: " + ex.getMessage());
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }
                return false;
            }
        }
    }

    public static final int REQUEST_DIR_CHOOSER = 2002;

    public void launchDirectoryPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQUEST_DIR_CHOOSER);
        } catch (Throwable t) {
            Log.w(TAG, "Cannot launch directory picker: " + t.getMessage());
            if (webViewHost != null && webViewHost.getWebView() != null) {
                webViewHost.getWebView().evaluateJavascript("window.__onDirectoryPicked && window.__onDirectoryPicked(null);", null);
            }
        }
    }

    public void ensureRecordAudioPermission(final Runnable onGranted, final Runnable onDenied) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                pendingAudioGrantedCallback = onGranted;
                pendingAudioDeniedCallback = onDenied;
                requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},
                        REQUEST_RECORD_AUDIO);
                return;
            }
        }
        if (onGranted != null) {
            onGranted.run();
        }
    }

    public void handleWebPermissionRequest(final android.webkit.PermissionRequest request) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (request == null) {
                    return;
                }
                int expectedCorePort = getTrustedCorePort();
                int activeRelayPort = getActiveRemoteRelayPort();
                Uri origin = request.getOrigin();
                if (!AgyWebChromeClient.isTrustedAppPermissionOrigin(origin, expectedCorePort, activeRelayPort)) {
                    Log.w(TAG, "handleWebPermissionRequest denied untrusted origin="
                            + SensitiveDataRedactor.safeUrl(origin != null ? origin.toString() : null)
                            + " expectedCorePort=" + expectedCorePort
                            + " activeRelayPort=" + activeRelayPort);
                    try {
                        request.deny();
                    } catch (Throwable t) {
                        Log.w(TAG, "request.deny failed: " + t.getMessage());
                    }
                    return;
                }
                String[] resources = request.getResources();
                boolean needsAudio = false;
                boolean needsVideo = false;
                if (resources != null) {
                    for (String res : resources) {
                        if (android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)) {
                            needsAudio = true;
                        } else if (android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)) {
                            needsVideo = true;
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    List<String> missing = new ArrayList<>();
                    if (needsAudio && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                            != PackageManager.PERMISSION_GRANTED) {
                        missing.add(android.Manifest.permission.RECORD_AUDIO);
                    }
                    if (needsVideo && checkSelfPermission(android.Manifest.permission.CAMERA)
                            != PackageManager.PERMISSION_GRANTED) {
                        missing.add(android.Manifest.permission.CAMERA);
                    }
                    if (!missing.isEmpty()) {
                        pendingWebPermissionRequest = request;
                        requestPermissions(missing.toArray(new String[0]), REQUEST_WEBVIEW_AUDIO);
                        return;
                    }
                }
                try {
                    request.grant(resources);
                } catch (Throwable t) {
                    Log.w(TAG, "request.grant failed: " + t.getMessage());
                }
            }
        });
    }

    public void cancelWebPermissionRequest(android.webkit.PermissionRequest request) {
        if (pendingWebPermissionRequest == request) {
            pendingWebPermissionRequest = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_VOICE_RECOGNITION) {
            com.agy.voice.VoiceBridge.onActivityRecognitionResult(this, resultCode, data);
            return;
        }
        if (requestCode == REQUEST_DIR_CHOOSER) {
            String realPath = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri treeUri = data.getData();
                try {
                    grantUriPermission(getPackageName(), treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
                try {
                    getContentResolver().takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
                realPath = com.agy.util.DocumentsContractHelper.resolveTreeUriToPath(this, treeUri);
            }
            if (webViewHost != null && webViewHost.getWebView() != null) {
                final String path = realPath;
                webViewHost.getWebView().post(new Runnable() {
                    @Override
                    public void run() {
                        String jsArg = path != null ? org.json.JSONObject.quote(path) : "null";
                        webViewHost.getWebView().evaluateJavascript(
                                "window.__onDirectoryPicked && window.__onDirectoryPicked(" + jsArg + ");", null);
                    }
                });
            }
            return;
        }
        if (requestCode == REQUEST_FILE_CHOOSER) {
            if (filePathCallback != null) {
                Uri[] results = null;
                try {
                    results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                } catch (Throwable t) {
                    Log.w(TAG, "parseResult error: " + t.getMessage());
                }
                if (results == null && resultCode == RESULT_OK && data != null) {
                    ClipData clipData = data.getClipData();
                    if (clipData != null && clipData.getItemCount() > 0) {
                        results = new Uri[clipData.getItemCount()];
                        for (int i = 0; i < clipData.getItemCount(); i++) {
                            results[i] = clipData.getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    } else if (data.getDataString() != null) {
                        results = new Uri[]{Uri.parse(data.getDataString())};
                    }
                }
                if (results != null) {
                    for (Uri uri : results) {
                        if (uri != null) {
                            try {
                                grantUriPermission(getPackageName(), uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Throwable ignored) {}
                            try {
                                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Throwable ignored) {}
                        }
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_POST_NOTIFICATIONS) {
            boolean granted = com.agy.core.AgentNotificationManager.hasNotificationPermission(this);
            deliverNotificationPermissionResult(granted);
            return;
        }
        if (requestCode == com.agy.ui.download.FileDownloader.REQUEST_STORAGE_DOWNLOAD) {
            WebView wv = (webViewHost != null) ? webViewHost.getWebView() : null;
            com.agy.ui.download.FileDownloader.onPermissionResult(this, wv, requestCode, grantResults);
            return;
        }
        if (requestCode == REQUEST_RECORD_AUDIO) {
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Runnable ok = pendingAudioGrantedCallback;
            Runnable fail = pendingAudioDeniedCallback;
            pendingAudioGrantedCallback = null;
            pendingAudioDeniedCallback = null;
            if (granted) {
                if (ok != null) ok.run();
            } else {
                setVoiceSttActive(false);
                if (fail != null) fail.run();
            }
            return;
        }
        if (requestCode == REQUEST_WEBVIEW_AUDIO) {
            android.webkit.PermissionRequest req = pendingWebPermissionRequest;
            pendingWebPermissionRequest = null;
            if (req != null) {
                boolean granted = grantResults != null && grantResults.length > 0;
                if (granted) {
                    for (int r : grantResults) {
                        if (r != PackageManager.PERMISSION_GRANTED) {
                            granted = false;
                            break;
                        }
                    }
                }
                try {
                    if (granted && AgyWebChromeClient.isTrustedAppPermissionOrigin(
                            req.getOrigin(), getTrustedCorePort(), getActiveRemoteRelayPort())) {
                        WebView activeWv = (remoteSessionHost != null && remoteSessionHost.isShowing())
                                ? remoteSessionHost.getActiveWebView()
                                : (webViewHost != null ? webViewHost.getWebView() : null);
                        if (activeWv != null) {
                            activeWv.onResume();
                        }
                        req.grant(req.getResources());
                    } else {
                        req.deny();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "WebView permission result grant/deny failed: " + t.getMessage());
                }
            }
        }
    }
}
