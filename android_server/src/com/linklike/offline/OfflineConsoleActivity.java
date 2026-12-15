package com.linklike.offline;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Native zero-dependency in-app WebView console for v6.5.0.
 * Opens http://127.0.0.1:<port>/ui directly inside the game process with seamless Back-to-game.
 */
public final class OfflineConsoleActivity extends Activity {
    private static final int REQ_FILE_PICK = 6501;

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;
    private Button backBtn;
    private TextView titleView;
    private Button reloadBtn;

    private String tr(String key, Object... args) {
        I18nManager i18n = OfflineApplication.getI18n();
        return i18n != null ? i18n.t(key, args) : key;
    }

    private void applyToolbarLabels() {
        if (backBtn != null) backBtn.setText(tr("act.back_to_game"));
        if (titleView != null) titleView.setText(tr("act.title"));
        if (reloadBtn != null) reloadBtn.setText(tr("act.reload"));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        int port = OfflineApplication.getActivePort();
        boolean isWelcome = getIntent() != null && getIntent().getBooleanExtra("welcome", false);
        String baseUrl = "http://127.0.0.1:" + port + (isWelcome ? "/ui?welcome=1" : "/ui");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#F5F7FB"));
        root.setFitsSystemWindows(true);

        // Clean light top toolbar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#FFFFFF"));
        bar.setPadding(dp(12), dp(10), dp(12), dp(10));
        bar.setElevation(dp(2));

        backBtn = makeBarButton(tr("act.back_to_game"), "#2563EB", "#FFFFFF");
        backBtn.setOnClickListener(v -> finish());

        titleView = new TextView(this);
        titleView.setText(tr("act.title"));
        titleView.setTextColor(Color.parseColor("#1E293B"));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        titleLp.setMargins(dp(8), 0, dp(8), 0);

        reloadBtn = makeBarButton(tr("act.reload"), "#E2E8F0", "#1E293B");
        reloadBtn.setOnClickListener(v -> {
            if (webView != null) webView.reload();
        });

        bar.addView(backBtn);
        bar.addView(titleView, titleLp);
        bar.addView(reloadBtn);

        View divider = new View(this);
        divider.setBackgroundColor(Color.parseColor("#E2E8F0"));
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        webView = new WebView(this);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void closeConsole() {
                runOnUiThread(() -> finish());
            }

            @JavascriptInterface
            public void refreshToolbar() {
                runOnUiThread(() -> applyToolbarLabels());
            }

            @JavascriptInterface
            public boolean hasAllFilesAccess() {
                return Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
            }

            @JavascriptInterface
            public void openAllFilesPermission() {
                runOnUiThread(() -> {
                    try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } else {
                            Toast.makeText(OfflineConsoleActivity.this, tr("act.perm_not_needed"), Toast.LENGTH_SHORT).show();
                        }
                    } catch (Exception e) {
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                        } catch (Exception ignored) {
                            Toast.makeText(OfflineConsoleActivity.this, tr("act.perm_manual"), Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, "AndroidConsole");

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = cb;
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(Intent.createChooser(intent, tr("act.chooser_save_db")), REQ_FILE_PICK);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }
        });
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String ua, String cd, String mime, long len) {
                exportSaveToDownloads(url);
            }
        });

        root.addView(webView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        setContentView(root);
        applyLightSystemBars();
        webView.loadUrl(baseUrl);
    }

    @SuppressWarnings("deprecation")
    private void applyLightSystemBars() {
        Window w = getWindow();
        if (w == null) return;
        try {
            w.setStatusBarColor(Color.parseColor("#FFFFFF"));
            w.setNavigationBarColor(Color.parseColor("#F5F7FB"));
        } catch (Throwable ignored) {}
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ctrl = w.getInsetsController();
            if (ctrl != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                         | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ctrl.setSystemBarsAppearance(mask, mask);
            }
        } else {
            View decor = w.getDecorView();
            if (decor != null) {
                decor.setSystemUiVisibility(decor.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
            }
        }
    }

    private void exportSaveToDownloads(final String urlStr) {
        new Thread(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(10000);
                if (conn.getResponseCode() != 200) {
                    throw new Exception("HTTP " + conn.getResponseCode());
                }
                File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                File outDir = new File(dlDir, "LinkLikeOffline");
                if (!outDir.exists()) outDir.mkdirs();
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                File outFile = new File(outDir, "linklike_save_" + stamp + ".db");
                try (InputStream in = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(outFile)) {
                    byte[] buf = new byte[16384];
                    int r;
                    while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
                }
                final String msg = tr("act.export_ok", outFile.getAbsolutePath());
                runOnUiThread(() -> Toast.makeText(OfflineConsoleActivity.this, msg, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                final String err = tr("act.export_failed", e.getMessage());
                runOnUiThread(() -> Toast.makeText(OfflineConsoleActivity.this, err, Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_PICK && filePathCallback != null) {
            Uri[] res = (resultCode == RESULT_OK && data != null && data.getData() != null)
                ? new Uri[]{data.getData()} : null;
            filePathCallback.onReceiveValue(res);
            filePathCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private Button makeBarButton(String text, String bgHex, String fgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(fgHex));
        b.setBackgroundColor(Color.parseColor(bgHex));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setMinimumHeight(dp(36));
        b.setMinHeight(dp(36));
        return b;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
