package com.agy.browser;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.agy.theme.ThemeColors;
import com.agy.theme.ThemePrefs;
import com.agy.theme.ThemeResolver;

/**
 * Interactive viewer/controller for the active isolated :browser tab.
 * Reparents the live WebView onto screen while visible and moves it back
 * offscreen on stop so CDP sessions stay alive.
 */
public final class AgentBrowserActivity extends Activity implements AgentBrowserTabManager.UiListener {

    private static final int REQUEST_FILE_CHOOSER = 2001;

    private AgentBrowserTabManager tabManager;
    private FrameLayout webContainer;
    private EditText urlInput;
    private Button backBtn;
    private Button fwdBtn;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean updatingUrlProgrammatically;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BrowserProcessInit.ensureInit(this);
        tabManager = AgentBrowserTabManager.getInstance(this);

        boolean dark = ThemeResolver.isDark(ThemePrefs.load(this), this);
        int bgColor = dark ? ThemeColors.COLOR_DARK : ThemeColors.COLOR_LIGHT;
        int barColor = dark ? 0xFF1E2228 : 0xFFEBECEE;
        int fgColor = dark ? 0xFFE8EAED : 0xFF202124;
        int inputBg = dark ? 0xFF2B3038 : 0xFFFFFFFF;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bgColor);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setBackgroundColor(barColor);
        int pad = dp(6);
        toolbar.setPadding(pad, pad, pad, pad);

        backBtn = makeNavButton("\u2190", fgColor, v -> tabManager.goBackActive());
        fwdBtn = makeNavButton("\u2192", fgColor, v -> tabManager.goForwardActive());
        Button reloadBtn = makeNavButton("\u21bb", fgColor, v -> tabManager.reloadActive());

        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setTextColor(fgColor);
        urlInput.setHintTextColor(dark ? 0xFF8E918F : 0xFF5F6368);
        urlInput.setHint("https://...");
        urlInput.setBackgroundColor(inputBg);
        urlInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        int inPad = dp(8);
        urlInput.setPadding(inPad, dp(6), inPad, dp(6));
        urlInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                tabManager.navigateActive(urlInput.getText().toString());
                return true;
            }
            return false;
        });

        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        urlLp.setMargins(dp(4), 0, dp(4), 0);

        Button newTabBtn = makeNavButton("+", fgColor, v -> tabManager.createTabSync("about:blank"));
        Button closeBtn = makeNavButton("\u00d7", fgColor, v -> finish());

        toolbar.addView(backBtn);
        toolbar.addView(fwdBtn);
        toolbar.addView(reloadBtn);
        toolbar.addView(urlInput, urlLp);
        toolbar.addView(newTabBtn);
        toolbar.addView(closeBtn);

        webContainer = new FrameLayout(this);
        webContainer.setBackgroundColor(bgColor);

        root.addView(toolbar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(webContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private Button makeNavButton(String label, int textColor, android.view.View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(textColor);
        b.setBackgroundColor(0x00000000);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setMinimumWidth(0);
        b.setMinWidth(dp(36));
        b.setMinimumHeight(0);
        b.setMinHeight(dp(36));
        b.setPadding(dp(6), dp(2), dp(6), dp(2));
        b.setOnClickListener(onClick);
        return b;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (tabManager != null && webContainer != null) {
            tabManager.attachActivityHost(webContainer, this);
        }
    }

    @Override
    protected void onStop() {
        if (tabManager != null && webContainer != null) {
            tabManager.detachActivityHost(webContainer);
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        super.onDestroy();
    }

    @Override
    public void onActiveTabChanged(String url, String title, boolean canGoBack, boolean canGoForward) {
        if (backBtn != null) {
            backBtn.setEnabled(canGoBack);
            backBtn.setAlpha(canGoBack ? 1.0f : 0.4f);
        }
        if (fwdBtn != null) {
            fwdBtn.setEnabled(canGoForward);
            fwdBtn.setAlpha(canGoForward ? 1.0f : 0.4f);
        }
        if (urlInput != null && !urlInput.hasFocus() && !updatingUrlProgrammatically) {
            updatingUrlProgrammatically = true;
            try {
                urlInput.setText(url != null ? url : "");
            } finally {
                updatingUrlProgrammatically = false;
            }
        }
    }

    @Override
    public boolean onShowFileChooser(
            ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params) {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
        }
        filePathCallback = callback;
        try {
            Intent intent = params != null ? params.createIntent() : new Intent(Intent.ACTION_GET_CONTENT);
            if (params == null) {
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
            }
            startActivityForResult(intent, REQUEST_FILE_CHOOSER);
            return true;
        } catch (Exception e) {
            filePathCallback = null;
            return false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_FILE_CHOOSER) {
            ValueCallback<Uri[]> cb = filePathCallback;
            filePathCallback = null;
            if (cb != null) {
                Uri[] results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                cb.onReceiveValue(results);
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }
}
