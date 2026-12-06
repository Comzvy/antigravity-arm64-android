package com.agy.browser;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.util.Log;

import com.agy.BuildConfig;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Main-process owner of the loopback CDP router for chrome-devtools-mcp.
 * Lazily binds {@link AgentBrowserService} in :browser on first non-external
 * CDP connection so idle RAM overhead stays zero until needed.
 */
public final class AgentBrowserCdpRouter implements CdpLoopbackProxyCore.BackendResolver {

    private static final String TAG = "AgentBrowserCdpRouter";
    public static final int DEFAULT_PORT = BuildConfig.GATEWAY_PORT + 10;

    private static final class AdapterEndpoint {
        final int port;
        final String token;

        AdapterEndpoint(int port, String token) {
            this.port = port;
            this.token = token;
        }
    }

    private final Context appContext;
    private final CdpLoopbackProxyCore core;
    private final Object bindLock = new Object();

    private volatile boolean bound = false;
    private volatile String cachedAdapterToken = null;

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            Log.i(TAG, "Bound to AgentBrowserService (:browser)");
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            Log.w(TAG, "AgentBrowserService disconnected; will re-bind on next CDP call");
            synchronized (bindLock) {
                bound = false;
            }
        }
    };

    public AgentBrowserCdpRouter(Context context) {
        this.appContext = context.getApplicationContext();
        this.core = new CdpLoopbackProxyCore(
                this.appContext.getFilesDir(),
                this.appContext.getCacheDir(),
                DEFAULT_PORT,
                this);
    }

    public void start() {
        try {
            int port = core.start();
            Log.i(TAG, "CDP router listening on http://127.0.0.1:" + port);
        } catch (IOException e) {
            Log.w(TAG, "Failed to start CDP router: " + e.getMessage());
        }
    }

    public void stop() {
        synchronized (bindLock) {
            if (bound) {
                try {
                    appContext.unbindService(serviceConnection);
                } catch (Throwable ignored) {
                }
                bound = false;
            }
        }
        core.stop();
    }

    public int getPort() {
        return core.getPort();
    }

    public String getActiveMode() {
        return core.getActiveBackendMode();
    }

    @Override
    public String getBuiltinAdapterToken() {
        return cachedAdapterToken;
    }

    @Override
    public int ensureBuiltinBackendPort() throws IOException {
        File stateFile = AgentBrowserService.getStateFile(appContext.getFilesDir());
        AdapterEndpoint existing = readReachableAdapterEndpoint(stateFile);
        if (existing != null) {
            cachedAdapterToken = existing.token;
            return existing.port;
        }

        ensureServiceBound();

        long deadline = System.currentTimeMillis() + 10000L;
        while (System.currentTimeMillis() < deadline) {
            AdapterEndpoint ep = readReachableAdapterEndpoint(stateFile);
            if (ep != null) {
                cachedAdapterToken = ep.token;
                return ep.port;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for AgentBrowserService", e);
            }
        }
        throw new IOException("Timed out waiting for :browser CDP adapter");
    }

    private void ensureServiceBound() throws IOException {
        synchronized (bindLock) {
            if (bound) {
                return;
            }
            Intent intent = new Intent(appContext, AgentBrowserService.class);
            boolean ok = appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE);
            if (!ok) {
                throw new IOException("bindService(AgentBrowserService) returned false");
            }
            bound = true;
        }
    }

    private static AdapterEndpoint readReachableAdapterEndpoint(File stateFile) {
        if (!stateFile.isFile() || stateFile.length() <= 0 || stateFile.length() > 512) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(stateFile)) {
            byte[] buf = new byte[(int) stateFile.length()];
            int read = com.agy.util.IoUtil.readFully(in, buf);
            String text = new String(buf, 0, read, StandardCharsets.UTF_8);
            String[] lines = text.trim().split("\\r?\\n");
            if (lines.length < 2) {
                return null;
            }
            int port = Integer.parseInt(lines[1].trim());
            if (port <= 0 || port > 65535) {
                return null;
            }
            String token = lines.length >= 3 ? lines[2].trim() : null;
            if (isPortReachable(port, 150)) {
                return new AdapterEndpoint(port, token != null && !token.isEmpty() ? token : null);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean isPortReachable(int port, int timeoutMs) {
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
