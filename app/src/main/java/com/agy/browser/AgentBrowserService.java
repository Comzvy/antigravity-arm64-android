package com.agy.browser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import com.agy.util.IoUtil;

import java.io.File;

/**
 * Isolated :browser process service that hosts Chromium WebView tabs and
 * exposes a CDP adapter over loopback for {@link AgentBrowserCdpRouter}.
 * Bound lazily via {@code Context.BIND_AUTO_CREATE}.
 */
public final class AgentBrowserService extends Service {

    private static final String TAG = "AgentBrowserService";
    private static final String CHANNEL_ID = "agent_browser_channel";
    private static final int NOTIFICATION_ID = 1002;

    private final IBinder binder = new Binder();
    private AgentBrowserTabManager tabManager;
    private AgentBrowserCdpAdapter cdpAdapter;
    private Thread readyWaiter;
    private volatile boolean destroyed;

    public static File getStateFile(File filesDir) {
        return new File(filesDir, "logs/agent_browser.state");
    }

    @Override
    public void onCreate() {
        super.onCreate();
        destroyed = false;
        BrowserProcessInit.ensureInit(this);

        tabManager = AgentBrowserTabManager.getInstance(this);
        tabManager.ensureAtLeastOneTab();

        cdpAdapter = new AgentBrowserCdpAdapter(tabManager);
        int adapterPort;
        try {
            adapterPort = cdpAdapter.start();
        } catch (Exception e) {
            Log.e(TAG, "Failed to start AgentBrowserCdpAdapter: " + e.getMessage(), e);
            return;
        }

        final int boundPort = adapterPort;
        readyWaiter = new Thread(() -> publishWhenLocalCdpReady(boundPort), "AgyBrowserReadyWaiter");
        readyWaiter.setDaemon(true);
        readyWaiter.start();

        postNotification();
    }

    private void publishWhenLocalCdpReady(int adapterPort) {
        long deadline = System.currentTimeMillis() + 5000L;
        while (!destroyed && System.currentTimeMillis() < deadline) {
            try {
                String body = cdpAdapter.getLocalClient().httpGetBody("/json/version");
                if (body != null && body.contains("Browser")) {
                    break;
                }
            } catch (Exception ignored) {
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (destroyed) {
            return;
        }
        File stateFile = getStateFile(getFilesDir());
        CdpConfigSeeder.writeSecretTextAtomic(stateFile,
                Process.myPid() + "\n" + adapterPort + "\n" + cdpAdapter.getAdapterToken() + "\n");
        Log.i(TAG, "AgentBrowser ready pid=" + Process.myPid() + " adapterPort=" + adapterPort);
    }

    private void postNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, "Agent Browser", NotificationManager.IMPORTANCE_LOW);
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
            Intent openIntent = new Intent(this, AgentBrowserActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, flags);

            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setContentTitle("Agent Browser")
                    .setContentText("Agent Browser active \u2014 Tap to view")
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.notify(NOTIFICATION_ID, b.build());
        } catch (Throwable ignored) {
        }
    }

    private void cancelNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIFICATION_ID);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (readyWaiter != null) {
            readyWaiter.interrupt();
        }
        IoUtil.deleteQuietly(getStateFile(getFilesDir()));
        cancelNotification();
        if (cdpAdapter != null) {
            cdpAdapter.stop();
        }
        if (tabManager != null) {
            tabManager.destroyAll();
        }
        super.onDestroy();
    }
}
