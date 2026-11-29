package com.agy.remote;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.agy.theme.ThemeManager;
import com.agy.ui.MainActivity;
import com.agy.ui.download.FileDownloader;
import com.agy.ui.webview.AgyWebChromeClient;

/**
 * Isolated in-app WebView overlay for connecting to a Desktop Antigravity
 * Remote Control session without exposing local AndroidBridge interfaces.
 */
public final class RemoteSessionHost {

    private static final String CHROME_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    private final MainActivity activity;
    private final ThemeManager themeManager;
    private final AgyWebChromeClient.FileChooserCallback fileChooserCallback;

    private LinearLayout container;
    private LinearLayout topBar;
    private TextView backBtn;
    private TextView titleView;
    private TextView reloadBtn;
    private TextView externalBtn;
    private ProgressBar progressBar;
    private WebView remoteWebView;

    private String currentUrl = "";
    private String currentName = "Desktop";
    private boolean visible = false;

    public RemoteSessionHost(MainActivity activity, ThemeManager themeManager,
                             AgyWebChromeClient.FileChooserCallback fileChooserCallback) {
        this.activity = activity;
        this.themeManager = themeManager;
        this.fileChooserCallback = fileChooserCallback;
    }

    public boolean isShowing() {
        return visible && container != null && container.getVisibility() == View.VISIBLE;
    }

    public void attachTo(FrameLayout rootLayout) {
        if (container != null || rootLayout == null) {
            return;
        }
        container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setVisibility(View.GONE);
        container.setClickable(true);
        container.setFocusable(true);

        topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        int padH = dp(10);
        int barH = dp(46);
        topBar.setPadding(padH, 0, padH, 0);

        backBtn = makeBarButton("← Local", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                disconnect();
            }
        });
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        backLp.rightMargin = dp(8);
        topBar.addView(backBtn, backLp);

        titleView = new TextView(activity);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(titleView, titleLp);

        reloadBtn = makeBarButton("↻", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (remoteWebView != null) {
                    remoteWebView.reload();
                }
            }
        });
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.leftMargin = dp(6);
        topBar.addView(reloadBtn, btnLp);

        externalBtn = makeBarButton("↗", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openInExternalBrowser(currentUrl);
            }
        });
        topBar.addView(externalBtn, btnLp);

        container.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, barH));

        progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        container.addView(progressBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));

        remoteWebView = createIsolatedWebView();
        container.addView(remoteWebView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        applyTheme(themeManager);

        rootLayout.addView(container, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private TextView makeBarButton(String label, View.OnClickListener listener) {
        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        tv.setOnClickListener(listener);
        return tv;
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView createIsolatedWebView() {
        WebView wv = new WebView(activity);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUserAgentString(CHROME_MOBILE_UA);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
        }
        CookieManager.getInstance().setAcceptCookie(true);

        // Intentionally NO addJavascriptInterface() here: remote pages are untrusted.
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                if (request == null || request.getUrl() == null) return false;
                String scheme = request.getUrl().getScheme();
                if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                    openInExternalBrowser(request.getUrl().toString());
                    return true;
                }
                return false;
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (progressBar == null) return;
                if (newProgress >= 100) {
                    progressBar.setVisibility(View.GONE);
                } else {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(newProgress);
                }
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                activity.handleWebPermissionRequest(request);
            }

            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback,
                                             FileChooserParams fileChooserParams) {
                if (fileChooserCallback != null) {
                    return fileChooserCallback.onShowFileChooser(webView, callback, fileChooserParams);
                }
                return false;
            }
        });

        wv.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                FileDownloader.handleDownload(activity, wv, url, userAgent,
                        contentDisposition, mimetype, contentLength);
            }
        });

        return wv;
    }

    public void connect(String rawUrl, String name) {
        String normalized = RemoteDesktopManager.normalizeRemoteUrl(rawUrl);
        if (normalized == null) {
            return;
        }
        if (!RemoteDesktopManager.isOpenInApp(activity)) {
            openInExternalBrowser(normalized);
            return;
        }
        if (container == null) {
            return;
        }
        currentUrl = normalized;
        currentName = (name != null && !name.trim().isEmpty()) ? name.trim() : "Desktop";
        if (titleView != null) {
            titleView.setText("Remote · " + currentName);
        }
        container.setVisibility(View.VISIBLE);
        container.bringToFront();
        visible = true;
        if (remoteWebView != null) {
            remoteWebView.onResume();
            remoteWebView.loadUrl(normalized);
        }
    }

    public void disconnect() {
        visible = false;
        if (container != null) {
            container.setVisibility(View.GONE);
        }
        if (remoteWebView != null) {
            remoteWebView.stopLoading();
            remoteWebView.onPause();
        }
    }

    public boolean onBackPressed() {
        if (!isShowing()) {
            return false;
        }
        if (remoteWebView != null && remoteWebView.canGoBack()) {
            remoteWebView.goBack();
            return true;
        }
        disconnect();
        return true;
    }

    public void applyTheme(ThemeManager theme) {
        if (container == null || theme == null) return;
        boolean dark = theme.isDark();
        int bg = dark ? Color.parseColor("#0b0e17") : Color.parseColor("#ffffff");
        int barBg = dark ? Color.parseColor("#131826") : Color.parseColor("#f1f5f9");
        int fg = dark ? Color.parseColor("#f1f5f9") : Color.parseColor("#0f172a");
        int btnBg = dark ? Color.parseColor("#1e293b") : Color.parseColor("#e2e8f0");
        container.setBackgroundColor(bg);
        if (topBar != null) topBar.setBackgroundColor(barBg);
        if (titleView != null) titleView.setTextColor(fg);
        if (backBtn != null) {
            backBtn.setTextColor(fg);
            backBtn.setBackgroundColor(btnBg);
        }
        if (reloadBtn != null) {
            reloadBtn.setTextColor(fg);
            reloadBtn.setBackgroundColor(btnBg);
        }
        if (externalBtn != null) {
            externalBtn.setTextColor(fg);
            externalBtn.setBackgroundColor(btnBg);
        }
    }

    public void destroy() {
        if (remoteWebView != null) {
            try {
                remoteWebView.stopLoading();
                remoteWebView.destroy();
            } catch (Throwable ignored) {
            }
            remoteWebView = null;
        }
    }

    private void openInExternalBrowser(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Throwable ignored) {
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, activity.getResources().getDisplayMetrics()));
    }
}
