package com.agy.ui.splash;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.agy.theme.ThemeColors;
import com.agy.theme.ThemeManager;

import java.util.Objects;

/**
 * Owns the native splash overlay: displays {@link NativeSplashDotsView} while
 * loading and native themed error/retry/log-export views on transient restarts
 * or fatal failures. Uses zero {@code WebView} instances so no extra Chromium
 * renderer RAM is ever allocated or leaked.
 */
public final class SplashController {

    public static final int MODE_LOADING = 0;
    public static final int MODE_TRANSIENT = 1;
    public static final int MODE_ERROR = 2;

    private final Context context;
    private final FrameLayout container;
    private final NativeSplashDotsView loadingView;
    private final ScrollView overlayScroll;
    private final TextView titleView;
    private final TextView messageView;
    private final LinearLayout buttonContainer;
    private final Button retryButton;
    private final Button copyLogsButton;
    private final Button saveLogsButton;
    private final ThemeManager theme;
    private final FrameLayout root;
    private final float density;

    private SplashRetryListener retryListener;
    private boolean dismissed = false;
    private boolean fatalShown = false;
    private boolean destroyed = false;
    private int mode = MODE_LOADING;
    private String lastTransientMsg = null;

    public SplashController(Context context, ThemeManager theme, FrameLayout root) {
        this.context = context;
        this.theme = theme;
        this.root = root;
        this.density = context.getResources().getDisplayMetrics().density;

        this.container = new FrameLayout(context);
        this.container.setClickable(true);
        this.container.setFocusable(true);

        this.loadingView = new NativeSplashDotsView(context);
        FrameLayout.LayoutParams loadingParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        this.container.addView(this.loadingView, loadingParams);

        this.overlayScroll = new ScrollView(context);
        this.overlayScroll.setFillViewport(true);
        this.overlayScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        this.overlayScroll.setVisibility(View.GONE);

        LinearLayout overlayContent = new LinearLayout(context);
        overlayContent.setOrientation(LinearLayout.VERTICAL);
        overlayContent.setGravity(Gravity.CENTER);
        int pad = dp(24);
        overlayContent.setPadding(pad, pad, pad, pad);

        this.titleView = new TextView(context);
        this.titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        this.titleView.setTypeface(Typeface.DEFAULT_BOLD);
        this.titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        titleParams.bottomMargin = dp(10);
        overlayContent.addView(this.titleView, titleParams);

        this.messageView = new TextView(context);
        this.messageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        this.messageView.setGravity(Gravity.CENTER_HORIZONTAL);
        this.messageView.setLineSpacing(0f, 1.25f);
        this.messageView.setTextIsSelectable(true);
        LinearLayout.LayoutParams msgParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        overlayContent.addView(this.messageView, msgParams);

        this.buttonContainer = new LinearLayout(context);
        this.buttonContainer.setOrientation(LinearLayout.VERTICAL);
        this.buttonContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams btnContainerParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        btnContainerParams.topMargin = dp(20);

        this.retryButton = createActionButton("Retry");
        this.retryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                SplashRetryListener listener = retryListener;
                if (listener != null) {
                    try {
                        listener.onRetry();
                    } catch (Exception ignored) {
                    }
                }
            }
        });
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        this.retryButton.setMinWidth(dp(140));
        this.buttonContainer.addView(this.retryButton, retryParams);

        LinearLayout logBtnRow = new LinearLayout(context);
        logBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        logBtnRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams logRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        logRowParams.topMargin = dp(10);

        this.copyLogsButton = createActionButton("Copy Logs");
        this.copyLogsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                LogExporter.copyToClipboard(SplashController.this.context);
            }
        });
        logBtnRow.addView(this.copyLogsButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        this.saveLogsButton = createActionButton("Save Logs");
        this.saveLogsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                LogExporter.saveAndShare(SplashController.this.context);
            }
        });
        LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        saveParams.leftMargin = dp(10);
        logBtnRow.addView(this.saveLogsButton, saveParams);

        this.buttonContainer.addView(logBtnRow, logRowParams);
        overlayContent.addView(this.buttonContainer, btnContainerParams);

        this.overlayScroll.addView(overlayContent, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        this.container.addView(this.overlayScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        applyThemeColors();
    }

    private Button createActionButton(String label) {
        Button btn = new Button(context);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setSingleLine(true);
        btn.setMinHeight(0);
        btn.setMinimumHeight(0);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setPadding(dp(18), dp(9), dp(18), dp(9));
        btn.setStateListAnimator(null);
        return btn;
    }

    public View view() {
        return container;
    }

    public int mode() {
        return mode;
    }

    public boolean isFatalShown() {
        return fatalShown;
    }

    public void setRetryListener(SplashRetryListener listener) {
        this.retryListener = listener;
        if (mode == MODE_ERROR) {
            retryButton.setVisibility(listener != null ? View.VISIBLE : View.GONE);
        }
    }

    /** First render of the loading splash (before any show* call). */
    public void loadInitial() {
        if (destroyed) {
            return;
        }
        mode = MODE_LOADING;
        lastTransientMsg = null;
        applyThemeColors();
        showLoadingViews();
    }

    /** Show the animated loading splash again (startup or post-restart ready). */
    public void showLoading() {
        if (destroyed) {
            return;
        }
        boolean wasDismissed = dismissed;
        setVisible();
        if (wasDismissed || mode != MODE_LOADING) {
            mode = MODE_LOADING;
            lastTransientMsg = null;
            applyThemeColors();
            showLoadingViews();
        }
    }

    /** Non-fatal status (auto-restart running): overlay without Retry/log buttons. */
    public void showTransient(String message) {
        if (destroyed || fatalShown) {
            return;
        }
        if (!dismissed && mode == MODE_TRANSIENT && Objects.equals(lastTransientMsg, message)) {
            return;
        }
        setVisible();
        mode = MODE_TRANSIENT;
        lastTransientMsg = message;
        applyThemeColors();
        showOverlayViews("Restarting Antigravity", message, false);
    }

    /** Fail-closed startup failure: readable message with Retry and log export actions. */
    public void showFatalError(String message) {
        if (destroyed || fatalShown) {
            return;
        }
        fatalShown = true;
        mode = MODE_ERROR;
        lastTransientMsg = null;
        setVisible();
        applyThemeColors();
        showOverlayViews("Antigravity failed to start", message, true);
    }

    /** Called when a fresh ready generation begins; errors can be shown again. */
    public void clearFatal() {
        fatalShown = false;
        lastTransientMsg = null;
    }

    public void setVisible() {
        if (destroyed) {
            return;
        }
        dismissed = false;
        SplashAnim31.markDismissed(container, false);
        container.animate().cancel();
        container.setAlpha(1f);
        if (container.getVisibility() != View.VISIBLE) {
            container.setVisibility(View.VISIBLE);
        }
        if (root != null) {
            root.bringChildToFront(container);
        }
    }

    /** Idempotent; called by AndroidBridge.onUiReady() on the main thread. */
    public void dismiss() {
        if (dismissed || destroyed) {
            return;
        }
        dismissed = true;
        lastTransientMsg = null;
        SplashAnim31.markDismissed(container, true);
        container.animate()
                .alpha(0f)
                .setDuration(280)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!dismissed || destroyed) {
                            return;
                        }
                        loadingView.stopAnimation();
                        container.setVisibility(View.GONE);
                    }
                })
                .start();
    }

    /** Re-render the splash colors after a theme/configuration change. */
    public void refresh() {
        if (destroyed) {
            return;
        }
        applyThemeColors();
    }

    /** API31+: cross-fade the system splash into this native overlay. */
    public void installExitAnimation(Activity activity) {
        SplashExitInstaller.install(activity, container);
    }

    /** Releases native splash animators, decoded bitmap, and view references on Activity destroy. */
    public void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        dismissed = true;
        lastTransientMsg = null;
        retryListener = null;
        SplashAnim31.markDismissed(container, true);
        try {
            container.animate().cancel();
        } catch (Throwable ignored) {
        }
        try {
            loadingView.release();
        } catch (Throwable ignored) {
        }
        try {
            container.removeAllViews();
        } catch (Throwable ignored) {
        }
        if (root != null) {
            try {
                root.removeView(container);
            } catch (Throwable ignored) {
            }
        }
    }

    private void showLoadingViews() {
        overlayScroll.setVisibility(View.GONE);
        loadingView.setVisibility(View.VISIBLE);
        loadingView.startAnimation();
    }

    private void showOverlayViews(String title, String message, boolean showActions) {
        loadingView.stopAnimation();
        loadingView.setVisibility(View.GONE);
        titleView.setText(title != null ? title : "Antigravity");
        messageView.setText(message != null ? message : "unknown error");
        if (showActions) {
            buttonContainer.setVisibility(View.VISIBLE);
            retryButton.setVisibility(retryListener != null ? View.VISIBLE : View.GONE);
        } else {
            buttonContainer.setVisibility(View.GONE);
        }
        overlayScroll.setVisibility(View.VISIBLE);
        overlayScroll.scrollTo(0, 0);
    }

    private void applyThemeColors() {
        boolean dark = isDark();
        int bg = dark ? ThemeColors.COLOR_DARK : ThemeColors.COLOR_LIGHT;
        int fg = dark ? Color.WHITE : ThemeColors.COLOR_DARK;
        int fgMuted = Color.argb(191, Color.red(fg), Color.green(fg), Color.blue(fg));
        int fgBorder = Color.argb(217, Color.red(fg), Color.green(fg), Color.blue(fg));

        container.setBackgroundColor(bg);
        loadingView.setDark(dark);
        titleView.setTextColor(fg);
        messageView.setTextColor(fgMuted);

        GradientDrawable primaryBg = new GradientDrawable();
        primaryBg.setColor(fg);
        primaryBg.setCornerRadius(dp(6));
        retryButton.setBackground(primaryBg);
        retryButton.setTextColor(bg);

        GradientDrawable secondaryBgCopy = new GradientDrawable();
        secondaryBgCopy.setColor(Color.TRANSPARENT);
        secondaryBgCopy.setStroke(Math.max(1, dp(1)), fgBorder);
        secondaryBgCopy.setCornerRadius(dp(6));
        copyLogsButton.setBackground(secondaryBgCopy);
        copyLogsButton.setTextColor(fgBorder);

        GradientDrawable secondaryBgSave = new GradientDrawable();
        secondaryBgSave.setColor(Color.TRANSPARENT);
        secondaryBgSave.setStroke(Math.max(1, dp(1)), fgBorder);
        secondaryBgSave.setCornerRadius(dp(6));
        saveLogsButton.setBackground(secondaryBgSave);
        saveLogsButton.setTextColor(fgBorder);
    }

    private boolean isDark() {
        return theme == null || theme.isDark();
    }

    private int dp(int value) {
        return Math.round(value * density);
    }
}
