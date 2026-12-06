package com.agy.browser;

import android.app.Presentation;
import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages isolated WebView tabs inside the :browser process, hosting inactive
 * or background tabs on an offscreen VirtualDisplay + Presentation surface and
 * reparenting the active tab live when AgentBrowserActivity opens.
 */
public final class AgentBrowserTabManager {

    private static final String TAG = "AgentBrowserTabs";
    private static final Pattern CHROME_VER_PATTERN = Pattern.compile("Chrome/([0-9.]+)");

    public interface UiListener {
        void onActiveTabChanged(String url, String title, boolean canGoBack, boolean canGoForward);
        boolean onShowFileChooser(ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params);
    }

    public static final class TabEntry {
        public final WebView webView;
        public volatile String targetId;
        public volatile String url = "about:blank";
        public volatile String title = "";

        TabEntry(WebView webView) {
            this.webView = webView;
        }
    }

    private static AgentBrowserTabManager instance;

    private final Context appContext;
    private final Handler mainHandler;
    private final CopyOnWriteArrayList<TabEntry> tabs = new CopyOnWriteArrayList<>();
    private final Object targetSyncLock = new Object();

    private volatile TabEntry activeTab;
    private volatile int viewportWidth = 1280;
    private volatile int viewportHeight = 720;

    private HandlerThread imageThread;
    private Handler imageHandler;
    private ImageReader imageReader;
    private VirtualDisplay virtualDisplay;
    private Presentation presentation;
    private Context displayContext;
    private FrameLayout offscreenContainer;

    private FrameLayout activityContainer;
    private UiListener uiListener;
    private volatile boolean destroyed;

    private AgentBrowserTabManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.mainHandler = new Handler(Looper.getMainLooper());
        BrowserProcessInit.ensureInit(this.appContext);
    }

    /** Package-private constructor for pure-JVM singleton lifecycle tests. */
    AgentBrowserTabManager() {
        this.appContext = null;
        this.mainHandler = null;
    }

    public static AgentBrowserTabManager getInstance(Context context) {
        AgentBrowserTabManager created = null;
        AgentBrowserTabManager current;
        synchronized (AgentBrowserTabManager.class) {
            if (instance == null || instance.destroyed) {
                created = new AgentBrowserTabManager(context);
                instance = created;
            }
            current = instance;
        }
        if (created != null) {
            created.runOnMainSync(created::initOffscreenHost);
        }
        return current;
    }

    public static synchronized AgentBrowserTabManager peekInstance() {
        return (instance != null && !instance.destroyed) ? instance : null;
    }

    boolean isDestroyed() {
        return destroyed;
    }

    /** Package-private singleton acquisition helper for pure-JVM lifecycle tests. */
    static AgentBrowserTabManager getOrCreateForTest() {
        synchronized (AgentBrowserTabManager.class) {
            if (instance == null || instance.destroyed) {
                instance = new AgentBrowserTabManager();
            }
            return instance;
        }
    }

    private void initOffscreenHost() {
        if (destroyed || offscreenContainer != null) {
            return;
        }
        try {
            imageThread = new HandlerThread("AgyBrowserSurface");
            imageThread.start();
            imageHandler = new Handler(imageThread.getLooper());
            imageReader = ImageReader.newInstance(viewportWidth, viewportHeight, PixelFormat.RGBA_8888, 2);
            imageReader.setOnImageAvailableListener(reader -> {
                Image img = null;
                try {
                    img = reader.acquireLatestImage();
                } catch (Throwable ignored) {
                } finally {
                    if (img != null) {
                        img.close();
                    }
                }
            }, imageHandler);

            DisplayManager dm = (DisplayManager) appContext.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                virtualDisplay = dm.createVirtualDisplay(
                        "AgyAgentBrowser",
                        viewportWidth,
                        viewportHeight,
                        160,
                        imageReader.getSurface(),
                        0);
                if (virtualDisplay != null && virtualDisplay.getDisplay() != null) {
                    displayContext = appContext.createDisplayContext(virtualDisplay.getDisplay());
                    offscreenContainer = new FrameLayout(displayContext);
                    offscreenContainer.setLayoutParams(new ViewGroup.LayoutParams(viewportWidth, viewportHeight));
                    presentation = new Presentation(displayContext, virtualDisplay.getDisplay());
                    presentation.setContentView(offscreenContainer);
                    presentation.show();
                    Log.i(TAG, "Offscreen Presentation ready (" + viewportWidth + "x" + viewportHeight + ")");
                    return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "VirtualDisplay Presentation unavailable, using measured FrameLayout fallback: "
                    + t.getMessage());
            releaseOffscreenSurfaceOnly();
        }
        displayContext = null;
        offscreenContainer = new FrameLayout(appContext);
        layoutOffscreenContainer();
    }

    private void releaseOffscreenSurfaceOnly() {
        if (presentation != null) {
            try {
                presentation.dismiss();
            } catch (Throwable ignored) {
            }
            presentation = null;
        }
        if (virtualDisplay != null) {
            try {
                virtualDisplay.release();
            } catch (Throwable ignored) {
            }
            virtualDisplay = null;
        }
        if (imageReader != null) {
            try {
                imageReader.close();
            } catch (Throwable ignored) {
            }
            imageReader = null;
        }
        if (imageThread != null) {
            imageThread.quitSafely();
            imageThread = null;
            imageHandler = null;
        }
    }

    private void layoutOffscreenContainer() {
        if (offscreenContainer == null || virtualDisplay != null) {
            return;
        }
        int wSpec = View.MeasureSpec.makeMeasureSpec(viewportWidth, View.MeasureSpec.EXACTLY);
        int hSpec = View.MeasureSpec.makeMeasureSpec(viewportHeight, View.MeasureSpec.EXACTLY);
        offscreenContainer.measure(wSpec, hSpec);
        offscreenContainer.layout(0, 0, viewportWidth, viewportHeight);
    }

    public int[] getViewportSize() {
        return new int[]{viewportWidth, viewportHeight};
    }

    public void resizeViewport(int width, int height) {
        final int clampedW = Math.max(320, Math.min(3840, width));
        final int clampedH = Math.max(240, Math.min(2160, height));
        viewportWidth = clampedW;
        viewportHeight = clampedH;
        runOnMainSync(() -> {
            if (virtualDisplay != null && imageHandler != null) {
                try {
                    ImageReader nextReader = ImageReader.newInstance(
                            clampedW, clampedH, PixelFormat.RGBA_8888, 2);
                    nextReader.setOnImageAvailableListener(reader -> {
                        Image img = null;
                        try {
                            img = reader.acquireLatestImage();
                        } catch (Throwable ignored) {
                        } finally {
                            if (img != null) {
                                img.close();
                            }
                        }
                    }, imageHandler);
                    virtualDisplay.setSurface(nextReader.getSurface());
                    virtualDisplay.resize(clampedW, clampedH, 160);
                    ImageReader prev = imageReader;
                    imageReader = nextReader;
                    if (prev != null) {
                        prev.close();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "resize VirtualDisplay failed: " + t.getMessage());
                }
            }
            if (offscreenContainer != null) {
                ViewGroup.LayoutParams lp = offscreenContainer.getLayoutParams();
                if (lp != null) {
                    lp.width = clampedW;
                    lp.height = clampedH;
                    offscreenContainer.setLayoutParams(lp);
                }
                layoutOffscreenContainer();
            }
            for (TabEntry entry : tabs) {
                if (entry.webView.getParent() == offscreenContainer) {
                    entry.webView.setLayoutParams(new FrameLayout.LayoutParams(clampedW, clampedH));
                    layoutOffscreenContainer();
                }
            }
        });
    }

    public void ensureAtLeastOneTab() {
        if (destroyed || !tabs.isEmpty()) {
            return;
        }
        createTabSync("about:blank", true);
    }

    public TabEntry createTabSync(String url) {
        return createTabSync(url, true);
    }

    private TabEntry createTabSync(String url, boolean shouldLoadUrl) {
        final String effectiveUrl = (url == null || url.trim().isEmpty()) ? "about:blank" : url.trim();
        if (!CdpJsonUtil.isAllowedNavigationUrl(effectiveUrl)) {
            Log.w(TAG, "Blocked createTabSync for disallowed URL scheme");
            return null;
        }
        final TabEntry[] holder = new TabEntry[1];
        runOnMainSync(() -> {
            if (destroyed) {
                return;
            }
            initOffscreenHost();
            Context wvCtx = displayContext != null ? displayContext : appContext;
            WebView wv = new WebView(wvCtx);
            configureWebView(wv);
            TabEntry entry = new TabEntry(wv);
            entry.url = effectiveUrl;
            attachTabClients(entry);
            tabs.add(entry);
            setActiveTabOnMain(entry);
            wv.onResume();
            if (shouldLoadUrl) {
                wv.loadUrl(entry.url);
            }
            holder[0] = entry;
        });
        return holder[0];
    }

    @SuppressWarnings("deprecation")
    private void configureWebView(WebView wv) {
        WebSettings settings = wv.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setUserAgentString(buildDesktopChromeUserAgent(settings.getUserAgentString()));

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(wv, true);
    }

    private String buildDesktopChromeUserAgent(String baseUa) {
        String chromeVer = "130.0.0.0";
        String candidate = baseUa;
        if (candidate == null || candidate.isEmpty()) {
            try {
                candidate = WebSettings.getDefaultUserAgent(appContext);
            } catch (Throwable ignored) {
            }
        }
        if (candidate != null) {
            Matcher m = CHROME_VER_PATTERN.matcher(candidate);
            if (m.find()) {
                chromeVer = m.group(1);
            }
        }
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                + chromeVer + " Safari/537.36";
    }

    private void attachTabClients(TabEntry entry) {
        entry.webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request != null ? request.getUrl() : null;
                return shouldBlockNonWebUri(uri);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return shouldBlockNonWebUri(url != null ? Uri.parse(url) : null);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (url != null) {
                    entry.url = url;
                }
                notifyUiIfActive(entry);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null) {
                    entry.url = url;
                }
                String t = view.getTitle();
                if (t != null) {
                    entry.title = t;
                }
                notifyUiIfActive(entry);
            }
        });

        entry.webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onReceivedTitle(WebView view, String title) {
                if (title != null) {
                    entry.title = title;
                }
                notifyUiIfActive(entry);
            }

            @Override
            public boolean onCreateWindow(
                    WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                if (resultMsg == null || !(resultMsg.obj instanceof WebView.WebViewTransport)) {
                    return false;
                }
                TabEntry child = createTabSync("about:blank", false);
                if (child == null) {
                    return false;
                }
                ((WebView.WebViewTransport) resultMsg.obj).setWebView(child.webView);
                resultMsg.sendToTarget();
                return true;
            }

            @Override
            public boolean onShowFileChooser(
                    WebView webView,
                    ValueCallback<Uri[]> filePathCallback,
                    FileChooserParams fileChooserParams) {
                UiListener listener = uiListener;
                if (listener != null) {
                    return listener.onShowFileChooser(filePathCallback, fileChooserParams);
                }
                return false;
            }
        });
    }

    private static boolean shouldBlockNonWebUri(Uri uri) {
        if (uri == null) {
            return true;
        }
        return !CdpJsonUtil.isAllowedNavigationUrl(uri.toString());
    }

    public String createTargetAndAwaitId(
            String url, AgentBrowserCdpAdapter.LocalDevToolsClient client) throws IOException {
        String effectiveUrl = (url == null || url.trim().isEmpty()) ? "about:blank" : url.trim();
        if (!CdpJsonUtil.isAllowedNavigationUrl(effectiveUrl)) {
            throw new IOException("Blocked disallowed URL scheme");
        }
        synchronized (targetSyncLock) {
            Set<String> beforeIds = fetchTargetIdSet(client);
            TabEntry tab = createTabSync(effectiveUrl, true);
            if (tab == null) {
                throw new IOException("Failed to create WebView tab");
            }
            long deadline = System.currentTimeMillis() + 5000L;
            while (System.currentTimeMillis() < deadline) {
                List<String> currentIds = fetchTargetIdsOrdered(client);
                for (String id : currentIds) {
                    if (!beforeIds.contains(id)) {
                        tab.targetId = id;
                        return id;
                    }
                }
                try {
                    Thread.sleep(25);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for new CDP target", e);
                }
            }
            throw new IOException("Timed out waiting for WebView CDP target registration");
        }
    }

    public void syncMissingTargetIds(AgentBrowserCdpAdapter.LocalDevToolsClient client) {
        synchronized (targetSyncLock) {
            List<String> ids = fetchTargetIdsOrdered(client);
            if (ids.isEmpty()) {
                return;
            }
            Set<String> assigned = new HashSet<>();
            for (TabEntry entry : tabs) {
                if (entry.targetId != null) {
                    assigned.add(entry.targetId);
                }
            }
            List<String> unassignedIds = new ArrayList<>();
            for (String id : ids) {
                if (!assigned.contains(id)) {
                    unassignedIds.add(id);
                }
            }
            int idx = 0;
            for (TabEntry entry : tabs) {
                if (entry.targetId == null && idx < unassignedIds.size()) {
                    entry.targetId = unassignedIds.get(idx++);
                }
            }
        }
    }

    public boolean closeTabByTargetId(
            String targetId, AgentBrowserCdpAdapter.LocalDevToolsClient client) {
        if (targetId == null || targetId.isEmpty()) {
            return false;
        }
        syncMissingTargetIds(client);
        TabEntry found = null;
        for (TabEntry entry : tabs) {
            if (targetId.equals(entry.targetId)) {
                found = entry;
                break;
            }
        }
        if (found == null) {
            return false;
        }
        final TabEntry victim = found;
        runOnMainSync(() -> {
            tabs.remove(victim);
            detachFromParent(victim.webView);
            try {
                victim.webView.stopLoading();
                victim.webView.onPause();
                victim.webView.destroy();
            } catch (Throwable ignored) {
            }
            if (activeTab == victim) {
                TabEntry next = tabs.isEmpty() ? null : tabs.get(tabs.size() - 1);
                setActiveTabOnMain(next);
            }
        });
        return true;
    }

    public void activateTabByTargetId(
            String targetId, AgentBrowserCdpAdapter.LocalDevToolsClient client) {
        if (targetId == null || targetId.isEmpty()) {
            return;
        }
        syncMissingTargetIds(client);
        for (TabEntry entry : tabs) {
            if (targetId.equals(entry.targetId)) {
                runOnMainSync(() -> setActiveTabOnMain(entry));
                return;
            }
        }
    }

    public void attachActivityHost(FrameLayout container, UiListener listener) {
        runOnMainSync(() -> {
            activityContainer = container;
            uiListener = listener;
            ensureAtLeastOneTab();
            if (activeTab != null) {
                reparentTabTo(activeTab, container, true);
                notifyUiIfActive(activeTab);
            }
        });
    }

    public void detachActivityHost(FrameLayout container) {
        runOnMainSync(() -> {
            if (activityContainer != container) {
                return;
            }
            activityContainer = null;
            uiListener = null;
            if (activeTab != null && offscreenContainer != null) {
                reparentTabTo(activeTab, offscreenContainer, false);
            }
        });
    }

    public void navigateActive(String url) {
        final String safeUrl = CdpJsonUtil.normalizeUserNavigationUrl(url);
        if (safeUrl == null) {
            Log.w(TAG, "Blocked navigateActive for disallowed URL scheme");
            return;
        }
        runOnMainSync(() -> {
            ensureAtLeastOneTab();
            if (activeTab != null) {
                activeTab.webView.loadUrl(safeUrl);
            }
        });
    }

    public void goBackActive() {
        runOnMainSync(() -> {
            if (activeTab != null && activeTab.webView.canGoBack()) {
                activeTab.webView.goBack();
            }
        });
    }

    public void goForwardActive() {
        runOnMainSync(() -> {
            if (activeTab != null && activeTab.webView.canGoForward()) {
                activeTab.webView.goForward();
            }
        });
    }

    public void reloadActive() {
        runOnMainSync(() -> {
            if (activeTab != null) {
                activeTab.webView.reload();
            }
        });
    }

    public void destroyAll() {
        synchronized (AgentBrowserTabManager.class) {
            destroyed = true;
            if (instance == this) {
                instance = null;
            }
        }
        runOnMainSync(() -> {
            activityContainer = null;
            uiListener = null;
            activeTab = null;
            for (TabEntry entry : tabs) {
                detachFromParent(entry.webView);
                try {
                    entry.webView.stopLoading();
                    entry.webView.onPause();
                    entry.webView.destroy();
                } catch (Throwable ignored) {
                }
            }
            tabs.clear();
            releaseOffscreenSurfaceOnly();
            offscreenContainer = null;
        });
    }

    private void setActiveTabOnMain(TabEntry entry) {
        activeTab = entry;
        if (entry == null) {
            notifyUi(null);
            return;
        }
        FrameLayout targetHost = activityContainer != null ? activityContainer : offscreenContainer;
        if (targetHost != null) {
            reparentTabTo(entry, targetHost, activityContainer != null);
        }
        notifyUiIfActive(entry);
    }

    private void reparentTabTo(TabEntry entry, FrameLayout host, boolean matchParent) {
        detachFromParent(entry.webView);
        if (matchParent) {
            host.removeAllViews();
            host.addView(entry.webView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            host.addView(entry.webView, new FrameLayout.LayoutParams(viewportWidth, viewportHeight));
            layoutOffscreenContainer();
        }
        entry.webView.setVisibility(View.VISIBLE);
        entry.webView.bringToFront();
        entry.webView.onResume();
    }

    private static void detachFromParent(WebView wv) {
        if (wv.getParent() instanceof ViewGroup) {
            ((ViewGroup) wv.getParent()).removeView(wv);
        }
    }

    private void notifyUiIfActive(TabEntry entry) {
        if (entry == activeTab) {
            notifyUi(entry);
        }
    }

    private void notifyUi(TabEntry entry) {
        UiListener listener = uiListener;
        if (listener == null) {
            return;
        }
        Runnable task = () -> {
            UiListener l = uiListener;
            if (l == null) {
                return;
            }
            if (entry == null) {
                l.onActiveTabChanged("", "", false, false);
            } else {
                l.onActiveTabChanged(
                        entry.url,
                        entry.title,
                        entry.webView.canGoBack(),
                        entry.webView.canGoForward());
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            mainHandler.post(task);
        }
    }

    private Set<String> fetchTargetIdSet(AgentBrowserCdpAdapter.LocalDevToolsClient client) {
        return new HashSet<>(fetchTargetIdsOrdered(client));
    }

    private List<String> fetchTargetIdsOrdered(AgentBrowserCdpAdapter.LocalDevToolsClient client) {
        List<String> ids = new ArrayList<>();
        if (client == null) {
            return ids;
        }
        try {
            String raw = client.httpGetBody("/json/list");
            if (raw != null && raw.trim().startsWith("[")) {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj != null) {
                        String id = obj.optString("id", "");
                        if (!id.isEmpty()) {
                            ids.add(id);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return ids;
    }

    private void runOnMainSync(Runnable r) {
        if (mainHandler == null || Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                r.run();
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
