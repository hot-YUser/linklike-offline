package com.linklike.offline;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Native Material Design 3 in-app Offline Console (zero WebView dependencies).
 * Four clean tabs: Overview | Assets | Game | System.
 */
public final class OfflineConsoleActivity extends Activity {
    private static final int REQ_FILE_PICK = 6501;
    private static final int TAB_HOME = 0;
    private static final int TAB_ASSETS = 1;
    private static final int TAB_GAME = 2;
    private static final int TAB_SYSTEM = 3;

    private M3Ui.Colors c;
    private ConfigStore config;
    private SaveStore store;
    private AssetRouteHandler assets;
    private PackDownloadManager downloader;
    private M1ApiHandler api;
    private LocalHttpServer server;
    private I18nManager i18n;

    private int currentTab = TAB_HOME;
    private boolean welcomeMode = false;
    private boolean welcomeDismissed = false;
    private final Set<String> expandedGroups = new HashSet<>();

    private LinearLayout topBarInsetWrap;
    private LinearLayout navBarInsetWrap;
    private TextView topTitleView;
    private TextView topVerView;
    private ScrollView bodyScroll;
    private LinearLayout bodyContent;
    private FrameLayout snackHolder;
    private TextView snackView;

    private final FrameLayout[] navPills = new FrameLayout[4];
    private final M3Ui.IconDrawable[] navIcons = new M3Ui.IconDrawable[4];
    private final TextView[] navLabels = new TextView[4];

    // Live Pack Tab widgets updated in-place during downloads
    private LinearLayout assetsTabRoot;
    private TextView pmSummaryText;
    private TextView pmRatioText;
    private M3Ui.M3ProgressBar pmSummaryBar;
    private TextView pmBtnCore;
    private TextView pmBtnAll;
    private TextView pmBtnPerm;
    private LinearLayout pmActiveCard;
    private TextView pmActTitle;
    private TextView pmActPct;
    private M3Ui.M3ProgressBar pmActBar;
    private TextView pmActMeta;
    private LinearLayout pmActList;
    private TextView pmErrBanner;
    private LinearLayout pmGroupsBox;
    private String lastPackGroupsSig = "";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable snackHideTask = () -> {
        if (snackHolder != null) snackHolder.setVisibility(View.GONE);
    };
    private final Runnable packPollTask = new Runnable() {
        @Override
        public void run() {
            if (currentTab == TAB_ASSETS && !isFinishing() && !isDestroyed()) {
                boolean busy = refreshAssetsTabState();
                if (busy) {
                    mainHandler.postDelayed(this, 650L);
                }
            }
        }
    };

    private String tr(String key, Object... args) {
        return i18n != null ? i18n.t(key, args) : key;
    }

    private int dp(int v) {
        return M3Ui.dp(this, v);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        c = M3Ui.Colors.from(this);
        config = OfflineApplication.getConfig();
        store = OfflineApplication.getSaveStore();
        assets = OfflineApplication.getAssetHandler();
        downloader = OfflineApplication.getPackDownloader();
        api = OfflineApplication.getApiHandler();
        server = OfflineApplication.getServer();
        i18n = OfflineApplication.getI18n();

        welcomeMode = getIntent() != null && getIntent().getBooleanExtra("welcome", false);
        if (savedInstanceState != null) {
            currentTab = savedInstanceState.getInt("tab", TAB_HOME);
            welcomeDismissed = savedInstanceState.getBoolean("welcome_dismissed", false);
        }

        buildChrome();
        applyLightSystemBars();
        renderActiveTab();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("tab", currentTab);
        out.putBoolean("welcome_dismissed", welcomeDismissed);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (currentTab == TAB_ASSETS) {
            refreshAssetsTabState();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(packPollTask);
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void buildChrome() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(c.surfaceBg);

        // Top App Bar (64dp inside status-bar inset wrapper)
        topBarInsetWrap = new LinearLayout(this);
        topBarInsetWrap.setOrientation(LinearLayout.VERTICAL);
        topBarInsetWrap.setBackgroundColor(c.surfaceBg);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(8), 0, dp(16), 0);
        topBar.setMinimumHeight(dp(64));

        ImageView backBtn = new ImageView(this);
        backBtn.setImageDrawable(new M3Ui.IconDrawable(this, M3Ui.IconKind.BACK, c.onSurface, 24));
        backBtn.setScaleType(ImageView.ScaleType.CENTER);
        backBtn.setBackground(M3Ui.circleRipple(c.ripple));
        backBtn.setClickable(true);
        backBtn.setFocusable(true);
        backBtn.setOnClickListener(v -> finish());
        topBar.addView(backBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));

        topTitleView = new TextView(this);
        topTitleView.setTextColor(c.onSurface);
        topTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        topTitleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        topTitleView.setSingleLine(true);
        topTitleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(dp(8), 0, dp(8), 0);
        topBar.addView(topTitleView, titleLp);

        topVerView = new TextView(this);
        topVerView.setTextColor(c.onSurfaceVariant);
        topVerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        topBar.addView(topVerView);

        topBarInsetWrap.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(64)
        ));
        root.addView(topBarInsetWrap, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        // Center scrollable content + floating M3 Snackbar
        FrameLayout centerFrame = new FrameLayout(this);
        bodyScroll = new ScrollView(this);
        bodyScroll.setFillViewport(true);
        bodyScroll.setVerticalScrollBarEnabled(false);

        bodyContent = new LinearLayout(this);
        bodyContent.setOrientation(LinearLayout.VERTICAL);
        bodyContent.setPadding(dp(16), dp(4), dp(16), dp(24));
        bodyScroll.addView(bodyContent, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        centerFrame.addView(bodyScroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        snackHolder = new FrameLayout(this);
        snackHolder.setVisibility(View.GONE);
        snackHolder.setPadding(dp(16), 0, dp(16), dp(12));
        snackView = new TextView(this);
        snackView.setTextColor(c.inverseOnSurface);
        snackView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        snackView.setPadding(dp(16), dp(12), dp(16), dp(12));
        snackView.setBackground(M3Ui.roundedRect(c.inverseSurface, dp(12)));
        snackView.setElevation(dp(4));
        snackHolder.addView(snackView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        centerFrame.addView(snackHolder, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ));

        root.addView(centerFrame, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));

        // Bottom M3 Navigation Bar (80dp inside gesture-bar inset wrapper)
        navBarInsetWrap = new LinearLayout(this);
        navBarInsetWrap.setOrientation(LinearLayout.VERTICAL);
        navBarInsetWrap.setBackgroundColor(c.surfaceNav);

        LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setGravity(Gravity.CENTER_VERTICAL);
        navBar.setMinimumHeight(dp(76));
        navBar.setPadding(dp(8), dp(10), dp(8), dp(10));

        M3Ui.IconKind[] kinds = {M3Ui.IconKind.HOME, M3Ui.IconKind.ASSETS, M3Ui.IconKind.GAME, M3Ui.IconKind.SYSTEM};
        String[] navKeys = {"nav.home", "nav.assets", "nav.game", "nav.system"};

        for (int i = 0; i < 4; i++) {
            final int tabIdx = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setClickable(true);
            item.setFocusable(true);
            item.setBackground(M3Ui.rippleBackground(Color.TRANSPARENT, c.ripple, dp(16), dp(16), 0, 0));
            item.setOnClickListener(v -> switchTab(tabIdx));

            FrameLayout pill = new FrameLayout(this);
            M3Ui.IconDrawable icon = new M3Ui.IconDrawable(this, kinds[i], c.onSurfaceVariant, 22);
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            iv.setScaleType(ImageView.ScaleType.CENTER);
            pill.addView(iv, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
            item.addView(pill, new LinearLayout.LayoutParams(dp(64), dp(32)));

            TextView lbl = new TextView(this);
            lbl.setText(tr(navKeys[i]));
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            lbl.setSingleLine(true);
            lbl.setGravity(Gravity.CENTER);
            lbl.setPadding(0, dp(4), 0, 0);
            item.addView(lbl);

            navPills[i] = pill;
            navIcons[i] = icon;
            navLabels[i] = lbl;

            navBar.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        navBarInsetWrap.addView(navBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        root.addView(navBarInsetWrap, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
                topBarInsetWrap.setPadding(0, sys.top, 0, 0);
                navBarInsetWrap.setPadding(0, 0, 0, sys.bottom);
                return insets;
            });
        } else {
            root.setFitsSystemWindows(true);
        }

        setContentView(root);
    }

    @SuppressWarnings("deprecation")
    private void applyLightSystemBars() {
        Window w = getWindow();
        if (w == null) return;
        try {
            w.setStatusBarColor(c.surfaceBg);
            w.setNavigationBarColor(c.surfaceNav);
        } catch (Throwable ignored) {}
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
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

    private void switchTab(int tabIdx) {
        if (currentTab == tabIdx) return;
        currentTab = tabIdx;
        mainHandler.removeCallbacks(packPollTask);
        renderActiveTab();
        bodyScroll.post(() -> bodyScroll.scrollTo(0, 0));
    }

    private void updateNavAndHeader() {
        String[] navKeys = {"nav.home", "nav.assets", "nav.game", "nav.system"};
        for (int i = 0; i < 4; i++) {
            boolean active = (i == currentTab);
            navLabels[i].setText(tr(navKeys[i]));
            navLabels[i].setTextColor(active ? c.onSurface : c.onSurfaceVariant);
            navLabels[i].setTypeface(Typeface.create(active ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
            navIcons[i].setTintColor(active ? c.onSecondaryContainer : c.onSurfaceVariant);
            navPills[i].setBackground(M3Ui.roundedRect(active ? c.secondaryContainer : Color.TRANSPARENT, dp(999)));
        }

        String ver = config != null ? config.appVersion : "6.5.5";
        if (currentTab == TAB_HOME) {
            topTitleView.setText(tr("act.title"));
            topVerView.setText("v" + ver);
            topVerView.setVisibility(View.VISIBLE);
        } else {
            topTitleView.setText(tr(navKeys[currentTab]));
            topVerView.setVisibility(View.GONE);
        }
    }

    private void renderActiveTab() {
        updateNavAndHeader();
        bodyContent.removeAllViews();
        assetsTabRoot = null;
        lastPackGroupsSig = "";

        if (config == null || store == null) return;

        switch (currentTab) {
            case TAB_HOME:
                renderHomeTab();
                break;
            case TAB_ASSETS:
                renderAssetsTab();
                break;
            case TAB_GAME:
                renderGameTab();
                break;
            case TAB_SYSTEM:
                renderSystemTab();
                break;
        }
    }

    private void renderHomeTab() {
        int installedPacks = assets != null ? assets.countInstalledSemanticPacks() : 0;

        if (welcomeMode && !welcomeDismissed && installedPacks == 0) {
            LinearLayout wCard = new LinearLayout(this);
            wCard.setOrientation(LinearLayout.VERTICAL);
            wCard.setPadding(dp(18), dp(18), dp(18), dp(16));
            wCard.setBackground(M3Ui.roundedRect(c.primaryContainer, dp(24)));

            TextView wt = new TextView(this);
            wt.setText(tr("welcome.title"));
            wt.setTextColor(c.onPrimaryContainer);
            wt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            wt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            wCard.addView(wt);

            TextView wb = new TextView(this);
            wb.setText(tr("welcome.body"));
            wb.setTextColor(c.onPrimaryContainer);
            wb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            wb.setPadding(0, dp(6), 0, dp(14));
            wCard.addView(wb);

            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView bCore = M3Ui.pillButton(this, c, tr("welcome.btn_core_static"), M3Ui.ButtonStyle.FILLED, v -> {
                welcomeDismissed = true;
                if (downloader != null) downloader.enqueueGroup("core_rec");
                switchTab(TAB_ASSETS);
            });
            TextView bAll = M3Ui.pillButton(this, c, tr("welcome.btn_all_static"), M3Ui.ButtonStyle.TONAL, v -> {
                welcomeDismissed = true;
                if (downloader != null) downloader.enqueueGroup("all");
                switchTab(TAB_ASSETS);
            });
            TextView bSkip = M3Ui.pillButton(this, c, tr("btn.skip"), M3Ui.ButtonStyle.TEXT, v -> {
                welcomeDismissed = true;
                renderActiveTab();
            });

            LinearLayout.LayoutParams lpCore = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lpCore.setMargins(0, 0, dp(8), 0);
            LinearLayout.LayoutParams lpAll = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lpAll.setMargins(0, 0, dp(4), 0);
            btnRow.addView(bCore, lpCore);
            btnRow.addView(bAll, lpAll);
            btnRow.addView(bSkip);
            wCard.addView(btnRow);

            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            wlp.setMargins(0, 0, 0, dp(14));
            bodyContent.addView(wCard, wlp);
        }

        // Compact Status Card
        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setPadding(dp(18), dp(18), dp(18), dp(16));
        statusCard.setBackground(M3Ui.roundedRect(c.surfaceCard, dp(24)));

        LinearLayout topLine = new LinearLayout(this);
        topLine.setOrientation(LinearLayout.HORIZONTAL);
        topLine.setGravity(Gravity.CENTER_VERTICAL);

        boolean hookOk = NativeBridge.isHooked();
        TextView hookPill = M3Ui.statusPill(this,
            tr(hookOk ? "status.hook_ok" : "status.hook_off"),
            hookOk ? c.okBg : c.errorContainer,
            hookOk ? c.okFg : c.onErrorContainer);

        TextView summaryLine = new TextView(this);
        summaryLine.setText(assets != null ? assets.getStatusSummary() : "");
        summaryLine.setTextColor(c.onSurfaceVariant);
        summaryLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        summaryLine.setSingleLine(true);
        summaryLine.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.setMargins(dp(10), 0, 0, 0);

        topLine.addView(hookPill);
        topLine.addView(summaryLine, slp);
        statusCard.addView(topLine);

        View div = new View(this);
        div.setBackgroundColor(c.outlineVariant);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        dlp.setMargins(0, dp(14), 0, dp(12));
        statusCard.addView(div, dlp);

        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.HORIZONTAL);
        String[][] stats = {
            {tr("stat.adv"), String.valueOf(store.countSaveTable("adv_watched"))},
            {tr("stat.rhythm"), String.valueOf(store.countSaveTable("rhythm_scores"))},
            {tr("stat.gacha"), String.valueOf(store.countSaveTable("gacha_history"))},
            {tr("stat.quest"), String.valueOf(store.countSaveTable("quest_clears"))}
        };
        for (String[] pair : stats) {
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER);

            TextView val = new TextView(this);
            val.setText(pair[1]);
            val.setTextColor(c.onSurface);
            val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            val.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            val.setGravity(Gravity.CENTER);

            TextView lbl = new TextView(this);
            lbl.setText(pair[0]);
            lbl.setTextColor(c.onSurfaceVariant);
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            lbl.setGravity(Gravity.CENTER);

            col.addView(val);
            col.addView(lbl);
            grid.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        statusCard.addView(grid);

        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scLp.setMargins(0, 0, 0, dp(14));
        bodyContent.addView(statusCard, scLp);

        // Quick Settings Group
        bodyContent.addView(M3Ui.sectionHeader(this, c, tr("sec.quick"), 4));

        List<View> quickRows = new ArrayList<>();
        quickRows.add(M3Ui.preferenceRow(this, c, tr("field.language"), getLanguageDisplayLabel(), true, v -> openLanguagePicker()));
        quickRows.add(M3Ui.preferenceRow(this, c, tr("field.time_mode"), getTimeDisplayLabel(), true, v -> openClockPicker()));
        quickRows.add(M3Ui.preferenceRow(this, c, tr("field.gacha_filter"), getGachaFilterDisplayLabel(), true, v -> openGachaFilterPicker()));
        quickRows.add(M3Ui.preferenceRow(this, c, tr("field.player_name"), store.getPlayerName(), true, v -> openProfileDialog()));
        bodyContent.addView(M3Ui.buildGroup(this, c, quickRows));
    }

    private void renderAssetsTab() {
        assetsTabRoot = new LinearLayout(this);
        assetsTabRoot.setOrientation(LinearLayout.VERTICAL);

        // Summary card
        LinearLayout sumCard = new LinearLayout(this);
        sumCard.setOrientation(LinearLayout.VERTICAL);
        sumCard.setPadding(dp(18), dp(18), dp(18), dp(16));
        sumCard.setBackground(M3Ui.roundedRect(c.surfaceCard, dp(24)));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        pmSummaryText = new TextView(this);
        pmSummaryText.setTextColor(c.onSurface);
        pmSummaryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        pmSummaryText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pmSummaryText.setSingleLine(true);
        pmSummaryText.setEllipsize(TextUtils.TruncateAt.END);

        pmRatioText = new TextView(this);
        pmRatioText.setTextColor(c.primary);
        pmRatioText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pmRatioText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pmRatioText.setPadding(dp(8), 0, 0, 0);

        topRow.addView(pmSummaryText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topRow.addView(pmRatioText);
        sumCard.addView(topRow);

        pmSummaryBar = new M3Ui.M3ProgressBar(this, c);
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        sblp.setMargins(0, dp(12), 0, dp(14));
        sumCard.addView(pmSummaryBar, sblp);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);

        pmBtnCore = M3Ui.pillButton(this, c, tr("btn.dl_core_static"), M3Ui.ButtonStyle.FILLED, v -> {
            if (downloader != null) downloader.enqueueGroup("core_rec");
            schedulePackPollNow();
        });
        pmBtnAll = M3Ui.pillButton(this, c, tr("btn.dl_all_static"), M3Ui.ButtonStyle.TONAL, v -> {
            if (downloader != null) downloader.enqueueGroup("all");
            schedulePackPollNow();
        });
        pmBtnPerm = M3Ui.pillButton(this, c, tr("btn.grant_perm"), M3Ui.ButtonStyle.OUTLINED, v -> openAllFilesPermission());

        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        b1Lp.setMargins(0, 0, dp(8), 0);
        LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        b2Lp.setMargins(0, 0, dp(8), 0);
        btns.addView(pmBtnCore, b1Lp);
        btns.addView(pmBtnAll, b2Lp);
        btns.addView(pmBtnPerm);
        sumCard.addView(btns);

        LinearLayout.LayoutParams sumLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sumLp.setMargins(0, 0, 0, dp(12));
        assetsTabRoot.addView(sumCard, sumLp);

        // Active Download Card (visible only when is_busy)
        pmActiveCard = new LinearLayout(this);
        pmActiveCard.setOrientation(LinearLayout.VERTICAL);
        pmActiveCard.setPadding(dp(18), dp(16), dp(18), dp(14));
        pmActiveCard.setBackground(M3Ui.roundedRect(c.surfaceCard, dp(24)));
        pmActiveCard.setVisibility(View.GONE);

        LinearLayout actTop = new LinearLayout(this);
        actTop.setOrientation(LinearLayout.HORIZONTAL);
        actTop.setGravity(Gravity.CENTER_VERTICAL);
        pmActTitle = new TextView(this);
        pmActTitle.setTextColor(c.onSurface);
        pmActTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pmActTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pmActPct = new TextView(this);
        pmActPct.setTextColor(c.primary);
        pmActPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pmActPct.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        actTop.addView(pmActTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actTop.addView(pmActPct);
        pmActiveCard.addView(actTop);

        pmActBar = new M3Ui.M3ProgressBar(this, c);
        LinearLayout.LayoutParams abl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        abl.setMargins(0, dp(10), 0, dp(8));
        pmActiveCard.addView(pmActBar, abl);

        pmActMeta = new TextView(this);
        pmActMeta.setTextColor(c.onSurfaceVariant);
        pmActMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pmActiveCard.addView(pmActMeta);

        pmActList = new LinearLayout(this);
        pmActList.setOrientation(LinearLayout.VERTICAL);
        pmActiveCard.addView(pmActList);

        LinearLayout actBtns = new LinearLayout(this);
        actBtns.setOrientation(LinearLayout.HORIZONTAL);
        actBtns.setPadding(0, dp(12), 0, 0);
        TextView btnPause = M3Ui.pillButton(this, c, tr("btn.cancel_dl"), M3Ui.ButtonStyle.DANGER_TONAL, v -> {
            if (downloader != null) downloader.cancelAll();
            schedulePackPollNow();
        });
        TextView btnBg = M3Ui.pillButton(this, c, tr("btn.bg_dl"), M3Ui.ButtonStyle.TEXT, v -> finish());
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.setMargins(0, 0, dp(8), 0);
        actBtns.addView(btnPause, plp);
        actBtns.addView(btnBg);
        pmActiveCard.addView(actBtns);

        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        acLp.setMargins(0, 0, 0, dp(12));
        assetsTabRoot.addView(pmActiveCard, acLp);

        // Error Banner (only if last_error present)
        pmErrBanner = new TextView(this);
        pmErrBanner.setTextColor(c.onErrorContainer);
        pmErrBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        pmErrBanner.setPadding(dp(16), dp(12), dp(16), dp(12));
        pmErrBanner.setBackground(M3Ui.roundedRect(c.errorContainer, dp(16)));
        pmErrBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams errLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        errLp.setMargins(0, 0, 0, dp(12));
        assetsTabRoot.addView(pmErrBanner, errLp);

        // Expandable Pack Groups
        pmGroupsBox = new LinearLayout(this);
        pmGroupsBox.setOrientation(LinearLayout.VERTICAL);
        assetsTabRoot.addView(pmGroupsBox);

        // Advanced Routing Group
        assetsTabRoot.addView(M3Ui.sectionHeader(this, c, tr("sec.routing"), 14));
        List<View> advRows = new ArrayList<>();
        advRows.add(M3Ui.switchRow(this, c, tr("field.remote_auto"), null, config.remoteAutoDownload, on -> {
            config.remoteAutoDownload = on;
            saveAndPush(false, true);
        }));
        advRows.add(M3Ui.switchRow(this, c, tr("field.auto_promote"), null, config.autoPromotePacks, on -> {
            config.autoPromotePacks = on;
            saveAndPush(false, false);
        }));
        advRows.add(M3Ui.preferenceRow(this, c, tr("field.concurrency"),
            getOptLabelForValue(
                new String[]{"8", "16", "24", "32", "48"},
                new String[]{tr("opt.conc_8"), tr("opt.conc_16"), tr("opt.conc_24"), tr("opt.conc_32"), tr("opt.conc_48")},
                String.valueOf(config.downloadConcurrency)),
            true, v -> openConcurrencyPicker()));
        advRows.add(M3Ui.preferenceRow(this, c, tr("field.asset_mode"), getAssetModeDisplayLabel(), true, v -> openAssetModePicker()));
        advRows.add(M3Ui.preferenceRow(this, c, tr("btn.paths_mirrors"), config.llpackDir, true, v -> openPathsDialog()));
        assetsTabRoot.addView(M3Ui.buildGroup(this, c, advRows));

        bodyContent.addView(assetsTabRoot);
        boolean busy = refreshAssetsTabState();
        if (busy) {
            mainHandler.postDelayed(packPollTask, 650L);
        }
    }

    private void schedulePackPollNow() {
        mainHandler.removeCallbacks(packPollTask);
        mainHandler.post(packPollTask);
    }

    private boolean refreshAssetsTabState() {
        if (assetsTabRoot == null || downloader == null) return false;
        try {
            JSONObject d = downloader.buildPacksStatusJson();
            long totalB = d.optLong("total_bytes", 0);
            long effB = d.has("effective_bytes") ? d.optLong("effective_bytes", 0) : d.optLong("installed_bytes", 0);
            long coreB = d.optLong("core_rec_bytes", 0);
            int coreCnt = d.optInt("core_rec_count", 0);
            int totalCnt = d.optInt("total_count", 0);
            int instCnt = d.optInt("installed_count", 0);
            int remHits = d.optInt("remote_hits", 0);
            long remB = d.optLong("remote_bytes", 0);
            boolean isBusy = d.optBoolean("is_busy", false);

            String baseSum = tr("pack.summary_fmt", fmtSz(effB), fmtSz(totalB), instCnt, totalCnt);
            if (remHits > 0) baseSum += tr("pack.summary_remote_hits", remHits, fmtSz(remB));
            pmSummaryText.setText(baseSum);
            pmRatioText.setText(instCnt + "/" + totalCnt);
            pmSummaryBar.setProgress(totalB > 0 ? (effB * 100f) / totalB : 0f);

            if (coreB > 0) pmBtnCore.setText(tr("btn.dl_core_fmt", fmtSz(coreB)));
            if (totalB > 0) pmBtnAll.setText(tr("btn.dl_all_fmt", fmtSz(totalB)));
            pmBtnPerm.setVisibility(hasAllFilesAccess() ? View.GONE : View.VISIBLE);

            String lastErr = d.optString("last_error", "");
            if (!lastErr.isEmpty()) {
                pmErrBanner.setText(tr("err.dl_prefix") + lastErr);
                pmErrBanner.setVisibility(View.VISIBLE);
            } else {
                pmErrBanner.setVisibility(View.GONE);
            }

            long batchTotal = d.optLong("batch_total_bytes", 0);
            if (isBusy && batchTotal > 0) {
                pmActiveCard.setVisibility(View.VISIBLE);
                long batchDone = d.optLong("batch_done_bytes", 0);
                double pct = Math.min(100.0, Math.max(0.0, (batchDone * 100.0) / batchTotal));
                boolean verifying = "verifying".equals(d.optString("active_state"));
                String stateTxt = tr(verifying ? "pack.state.verifying" : "pack.state.downloading");
                int workers = d.optInt("active_workers", 0);
                String wTxt = workers > 0 ? tr("pack.workers_fmt", workers) : "";
                pmActTitle.setText(stateTxt + " (" + d.optInt("batch_done_count") + "/" + d.optInt("batch_total_count") + wTxt + ")");
                pmActPct.setText(String.format(Locale.US, "%.1f%%", pct));
                pmActBar.setProgress((float) pct);

                double spdBps = d.optDouble("speed_bps", 0.0);
                double spdM = spdBps > 0 ? spdBps / 1048576.0 : 0.0;
                String spdTxt = spdM > 0.05
                    ? String.format(Locale.US, " · %.1f MB/s (%d Mbps)", spdM, Math.round((spdBps * 8.0) / 1_000_000.0))
                    : "";
                String etaTxt = fmtEta(d.optLong("batch_eta_sec", -1));
                if (!etaTxt.isEmpty()) etaTxt = " · " + etaTxt;
                pmActMeta.setText(fmtSz(batchDone) + " / " + fmtSz(batchTotal) + spdTxt + etaTxt);

                pmActList.removeAllViews();
                JSONArray actArr = d.optJSONArray("active_packs");
                if (actArr != null) {
                    for (int i = 0; i < actArr.length(); i++) {
                        JSONObject ap = actArr.optJSONObject(i);
                        if (ap == null) continue;
                        String tag = tr("verifying".equals(ap.optString("state")) ? "pack.tag.verify" : "pack.tag.dl");
                        TextView line = new TextView(this);
                        line.setText(tag + ap.optString("title") + "  " + String.format(Locale.US, "%.0f%%", ap.optDouble("pct", 0)));
                        line.setTextColor(c.onSurfaceVariant);
                        line.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                        line.setSingleLine(true);
                        line.setEllipsize(TextUtils.TruncateAt.END);
                        line.setPadding(0, dp(6), 0, 0);
                        pmActList.addView(line);
                    }
                }
            } else {
                pmActiveCard.setVisibility(View.GONE);
            }

            // Rebuild expandable pack groups only when statuses/expansion/integer pct buckets change
            JSONArray packs = d.optJSONArray("packs");
            if (packs != null) {
                StringBuilder sig = new StringBuilder(256);
                for (String gk : new String[]{"core", "cards", "audio", "movie"}) {
                    sig.append(expandedGroups.contains(gk) ? '1' : '0');
                }
                for (int i = 0; i < packs.length(); i++) {
                    JSONObject p = packs.optJSONObject(i);
                    if (p == null) continue;
                    sig.append('|').append(p.optString("status")).append(':').append(Math.round(p.optDouble("pct", 0)));
                }
                String sigStr = sig.toString();
                if (!sigStr.equals(lastPackGroupsSig)) {
                    lastPackGroupsSig = sigStr;
                    rebuildPackGroups(packs);
                }
            }
            return isBusy;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void rebuildPackGroups(JSONArray packs) {
        pmGroupsBox.removeAllViews();
        String[] order = {"core", "cards", "audio", "movie"};
        Map<String, List<JSONObject>> grouped = new HashMap<>();
        Map<String, String> labels = new HashMap<>();
        Map<String, Long> totals = new HashMap<>();
        Map<String, Integer> instCounts = new HashMap<>();

        for (int i = 0; i < packs.length(); i++) {
            JSONObject p = packs.optJSONObject(i);
            if (p == null) continue;
            String gk = p.optString("group");
            grouped.computeIfAbsent(gk, k -> new ArrayList<>()).add(p);
            labels.put(gk, p.optString("group_label", gk));
            totals.put(gk, totals.getOrDefault(gk, 0L) + p.optLong("size", 0));
            if ("installed".equals(p.optString("status"))) {
                instCounts.put(gk, instCounts.getOrDefault(gk, 0) + 1);
            }
        }

        for (String gk : order) {
            List<JSONObject> items = grouped.get(gk);
            if (items == null || items.isEmpty()) continue;
            boolean open = expandedGroups.contains(gk);
            int ins = instCounts.getOrDefault(gk, 0);
            long sz = totals.getOrDefault(gk, 0L);

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(M3Ui.roundedRect(c.surfaceCard, dp(20)));
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            cardLp.setMargins(0, 0, 0, dp(8));

            LinearLayout hdr = new LinearLayout(this);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);
            hdr.setPadding(dp(16), dp(12), dp(12), dp(12));
            hdr.setBackground(M3Ui.rippleBackground(Color.TRANSPARENT, c.ripple, dp(20), open ? dp(4) : dp(20), 0, 0));
            hdr.setOnClickListener(v -> {
                if (expandedGroups.contains(gk)) expandedGroups.remove(gk);
                else expandedGroups.add(gk);
                lastPackGroupsSig = "";
                refreshAssetsTabState();
            });

            ImageView expIcon = new ImageView(this);
            expIcon.setImageDrawable(new M3Ui.IconDrawable(this,
                open ? M3Ui.IconKind.EXPAND_LESS : M3Ui.IconKind.EXPAND_MORE, c.onSurfaceVariant, 20));
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(dp(20), dp(20));
            elp.setMargins(0, 0, dp(12), 0);
            hdr.addView(expIcon, elp);

            LinearLayout hTexts = new LinearLayout(this);
            hTexts.setOrientation(LinearLayout.VERTICAL);
            TextView hTitle = new TextView(this);
            hTitle.setText(labels.get(gk));
            hTitle.setTextColor(c.onSurface);
            hTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            hTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            TextView hSub = new TextView(this);
            hSub.setText(ins + "/" + items.size() + " · " + fmtSz(sz));
            hSub.setTextColor(c.onSurfaceVariant);
            hSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            hTexts.addView(hTitle);
            hTexts.addView(hSub);
            hdr.addView(hTexts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView grpDl = M3Ui.pillButton(this, c, tr("btn.dl_group"), M3Ui.ButtonStyle.TONAL, v -> {
                if (downloader != null) downloader.enqueueGroup(gk);
                schedulePackPollNow();
            });
            hdr.addView(grpDl);
            card.addView(hdr);

            if (open) {
                for (JSONObject p : items) {
                    View div = new View(this);
                    div.setBackgroundColor(c.surfaceBg);
                    card.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(16), dp(10), dp(12), dp(10));

                    String st = p.optString("status");
                    int pid = p.optInt("id");
                    long pSz = p.optLong("size", 0);
                    long pDone = p.optLong("done_bytes", 0);
                    double pPct = p.optDouble("pct", 0.0);
                    boolean deletable = p.optBoolean("deletable", false);

                    LinearLayout info = new LinearLayout(this);
                    info.setOrientation(LinearLayout.VERTICAL);
                    TextView pt = new TextView(this);
                    pt.setText(p.optString("title"));
                    pt.setTextColor(c.onSurface);
                    pt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);

                    String subSz = ("downloading".equals(st) || "partial".equals(st))
                        ? (fmtSz(pDone) + " / " + fmtSz(pSz)) : fmtSz(pSz);
                    String statusLabel = packStatusText(st, pPct);
                    TextView ps = new TextView(this);
                    ps.setText(subSz + " · " + statusLabel);
                    ps.setTextColor("installed".equals(st) ? c.okFg :
                        ("partial".equals(st) || "downloading".equals(st) || "verifying".equals(st) ? c.warnFg : c.onSurfaceVariant));
                    ps.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);

                    info.addView(pt);
                    info.addView(ps);
                    row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    if ("installed".equals(st)) {
                        if (deletable) {
                            TextView b = M3Ui.pillButton(this, c, tr("btn.remove"), M3Ui.ButtonStyle.TEXT, v -> {
                                if (downloader != null) downloader.deleteLocalPack(pid);
                                schedulePackPollNow();
                            });
                            row.addView(b);
                        }
                    } else if ("partial".equals(st)) {
                        TextView b = M3Ui.pillButton(this, c, tr("btn.resume"), M3Ui.ButtonStyle.TONAL, v -> {
                            if (downloader != null) downloader.enqueuePack(pid);
                            schedulePackPollNow();
                        });
                        row.addView(b);
                    } else if (!"downloading".equals(st) && !"verifying".equals(st) && !"queued".equals(st)) {
                        TextView b = M3Ui.pillButton(this, c, tr("btn.download"), M3Ui.ButtonStyle.TONAL, v -> {
                            if (downloader != null) downloader.enqueuePack(pid);
                            schedulePackPollNow();
                        });
                        row.addView(b);
                    }
                    card.addView(row);
                }
            }
            pmGroupsBox.addView(card, cardLp);
        }
    }

    private String packStatusText(String st, double pct) {
        if ("installed".equals(st)) return tr("pack.status.installed");
        if ("downloading".equals(st)) return String.format(Locale.US, "%.0f%%", pct);
        if ("verifying".equals(st)) return tr("pack.status.verifying");
        if ("queued".equals(st)) return tr("pack.status.queued");
        if ("partial".equals(st)) return tr("pack.status.partial", Math.round(pct));
        return tr("pack.status.cloud");
    }

    private void renderGameTab() {
        // 1. Header
        bodyContent.addView(M3Ui.sectionHeader(this, c, tr("sec.header"), 4));
        List<View> hdrRows = Arrays.asList(
            M3Ui.switchRow(this, c, tr("field.hdr_chapter"), null, config.headerShowChapterRank, on -> {
                config.headerShowChapterRank = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.hdr_bgm"), null, config.headerShowBgmPlayer, on -> {
                config.headerShowBgmPlayer = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.hdr_help"), null, config.headerShowHelp, on -> {
                config.headerShowHelp = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.hdr_offline"), null, config.headerShowOfflineBadge, on -> {
                config.headerShowOfflineBadge = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.hdr_offline_con"), null, config.headerOfflineBadgeOpensConsole, on -> {
                config.headerOfflineBadgeOpensConsole = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.hdr_jewel"), null, config.headerShowJewel, on -> {
                config.headerShowJewel = on; saveAndPush(false, false);
            })
        );
        bodyContent.addView(M3Ui.buildGroup(this, c, hdrRows));

        // 2. Gameplay
        bodyContent.addView(M3Ui.sectionHeader(this, c, tr("sec.gameplay"), 18));
        List<View> gpRows = Arrays.asList(
            M3Ui.switchRow(this, c, tr("field.beginner_mission"), null, config.showBeginnerMission, on -> {
                config.showBeginnerMission = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.hide_badges"), null, config.hideRedBadges, on -> {
                config.hideRedBadges = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.missions_done"), null, config.missionsDefaultCompleted, on -> {
                config.missionsDefaultCompleted = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.max_levels"), null, config.maxAllLevels, on -> {
                config.maxAllLevels = on; saveAndPush(true, false);
            }),
            M3Ui.switchRow(this, c, tr("field.login_bonus"), null, config.enableLoginBonus, on -> {
                config.enableLoginBonus = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.movie_size"), null, config.showMovieDownloadSize, on -> {
                config.showMovieDownloadSize = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.disable_vol_protect"), null, config.disableVolumeAutoProtect, on -> {
                config.disableVolumeAutoProtect = on; saveAndPush(false, false);
            }),
            M3Ui.preferenceRow(this, c, tr("field.home_bgm"),
                "v5".equalsIgnoreCase(config.homeBgmMode) ? tr("opt.bgm_v5") : tr("opt.bgm_v6"),
                true, v -> openHomeBgmPicker()),
            M3Ui.preferenceRow(this, c, tr("field.unlock_mode"),
                config.unlockAll ? tr("opt.unlock_all") : tr("opt.unlock_prog"),
                true, v -> openUnlockModePicker())
        );
        bodyContent.addView(M3Ui.buildGroup(this, c, gpRows));

        // 3. Gacha
        bodyContent.addView(M3Ui.sectionHeader(this, c, tr("sec.gacha"), 18));
        List<View> gachaRows = Arrays.asList(
            M3Ui.preferenceRow(this, c, tr("field.gacha_filter"), getGachaFilterDisplayLabel(), true, v -> openGachaFilterPicker()),
            M3Ui.preferenceRow(this, c, tr("field.gacha_sort"),
                "oldest".equalsIgnoreCase(config.gachaSortOrder) ? tr("opt.gs_oldest") : tr("opt.gs_newest"),
                true, v -> openGachaSortPicker()),
            M3Ui.preferenceRow(this, c, tr("field.gacha_pin"), getPinnedGachaLabel(), true, v -> openPinnedGachaPicker())
        );
        bodyContent.addView(M3Ui.buildGroup(this, c, gachaRows));

        // 4. Title Menu
        bodyContent.addView(M3Ui.sectionHeader(this, c, tr("sec.title_menu"), 18));
        List<View> titleRows = Arrays.asList(
            M3Ui.switchRow(this, c, tr("field.title_credits"), null, config.titleShowCredits, on -> {
                config.titleShowCredits = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.title_copyright"), null, config.titleShowCopyright, on -> {
                config.titleShowCopyright = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.title_clear_cache"), null, config.titleShowClearCache, on -> {
                config.titleShowClearCache = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.title_notice"), null, config.titleShowImportantNotice, on -> {
                config.titleShowImportantNotice = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.title_refund"), null, config.titleShowRefundInfo, on -> {
                config.titleShowRefundInfo = on; saveAndPush(false, false);
            }),
            M3Ui.switchRow(this, c, tr("field.title_legacy"), null, config.titleShowLegacyOnlineButtons, on -> {
                config.titleShowLegacyOnlineButtons = on; saveAndPush(false, false);
            })
        );
        bodyContent.addView(M3Ui.buildGroup(this, c, titleRows));
    }

    private void renderSystemTab() {
        // 1. Save data & Cache
        bodyContent.addView(M3Ui.sectionHeader(this, c, tr("sec.save"), 4));
        List<View> saveRows = Arrays.asList(
            M3Ui.preferenceRow(this, c, tr("btn.export_save"), null, true, v -> exportSaveDirectly()),
            M3Ui.preferenceRow(this, c, tr("btn.import_save"), null, true, v -> confirmAndImportSave()),
            M3Ui.preferenceRow(this, c, tr("btn.clear_cache"), null, true, v -> confirmAndClearCache())
        );
        bodyContent.addView(M3Ui.buildGroup(this, c, saveRows));

        // 2. Translation & Hot Preview
        String effLang = i18n != null ? i18n.getEffectiveLang() : "en";
        String extDir = i18n != null ? i18n.getExternalLocaleDirDisplay(effLang) : "";
        bodyContent.addView(M3Ui.sectionHeader(this, c, tr("sec.i18n"), 18));
        List<View> i18nRows = Arrays.asList(
            M3Ui.preferenceRow(this, c, tr("field.language"), getLanguageDisplayLabel(), true, v -> openLanguagePicker()),
            M3Ui.switchRow(this, c, tr("field.i18n_collect"), null, config.translatorCollectMissing, on -> {
                config.translatorCollectMissing = on;
                config.save();
                if (i18n != null) i18n.syncToNative();
            }),
            M3Ui.preferenceRow(this, c, tr("btn.reload_i18n"), extDir, true, v -> {
                if (i18n != null) {
                    i18n.syncToNative();
                    showSnack(tr("banner.i18n_reloaded", i18n.getEffectiveLang(), i18n.getLastExternalOverrides()));
                    renderActiveTab();
                }
            }),
            M3Ui.preferenceRow(this, c, tr("btn.export_missing"), getI18nStatsLine(), true, v -> {
                if (i18n != null) {
                    String[] res = i18n.exportMissingToFile();
                    showSnack(tr("banner.i18n_exported", res[0], res[1]));
                }
            })
        );
        bodyContent.addView(M3Ui.buildGroup(this, c, i18nRows));

        // 3. About & Logs
        bodyContent.addView(M3Ui.sectionHeader(this, c, tr("sec.info"), 18));
        List<View> infoRows = Arrays.asList(
            M3Ui.preferenceRow(this, c, tr("btn.view_logs"), null, true, v -> showLogsDialog()),
            M3Ui.preferenceRow(this, c, tr("status.pkg_info"),
                config.packageId + " · " + OfflineApplication.getActivePort(), false, null)
        );
        bodyContent.addView(M3Ui.buildGroup(this, c, infoRows));
    }

    // ---- Pickers & Dialogs ----

    private void openLanguagePicker() {
        String[] vals = {"auto", "ja", "en", "zh-CN", "zh-TW"};
        String[] lbls = {
            tr("i18n.lang_auto"), tr("i18n.lang_ja"), tr("i18n.lang_en"),
            tr("i18n.lang_zh_cn"), tr("i18n.lang_zh_tw")
        };
        M3Ui.showRadioDialog(this, c, tr("field.language"), lbls, vals, config.language, tr("btn.cancel"), (val, lbl) -> {
            config.language = val;
            config.save();
            if (i18n != null) i18n.syncToNative();
            renderActiveTab();
            String eff = i18n != null ? i18n.getLangDisplayName(i18n.getEffectiveLang()) : lbl;
            showSnack(tr("banner.lang_saved", eff));
        });
    }

    private void openClockPicker() {
        String[] vals = {"fixed", "realtime", "custom"};
        String[] lbls = {tr("opt.time_fixed"), tr("opt.time_realtime"), tr("opt.time_custom")};
        M3Ui.showRadioDialog(this, c, tr("field.time_mode"), lbls, vals, config.timeMode, tr("btn.cancel"), (val, lbl) -> {
            if ("custom".equals(val)) {
                openCustomDateTimePickers();
            } else {
                config.timeMode = val;
                saveAndPush(false, false);
                renderActiveTab();
            }
        });
    }

    private void openCustomDateTimePickers() {
        final Calendar cal = Calendar.getInstance();
        try {
            if (config.customDateTime != null && !config.customDateTime.isEmpty()) {
                String norm = config.customDateTime.trim().replace(' ', 'T');
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US);
                Date d = sdf.parse(norm);
                if (d != null) cal.setTime(d);
            }
        } catch (Exception ignored) {}

        DatePickerDialog dpDlg = new DatePickerDialog(this, (view, yr, mo, day) -> {
            TimePickerDialog tpDlg = new TimePickerDialog(this, (tv, hr, min) -> {
                config.timeMode = "custom";
                config.customDateTime = String.format(Locale.US, "%04d-%02d-%02dT%02d:%02d", yr, mo + 1, day, hr, min);
                config.resetCustomTimeAnchor();
                saveAndPush(false, false);
                renderActiveTab();
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true);
            tpDlg.show();
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH));
        dpDlg.show();
    }

    private void openGachaFilterPicker() {
        String[] vals = {"all", "latest20", "105", "104", "103", "birthday", "special"};
        String[] lbls = {
            tr("opt.gf_all"), tr("opt.gf_latest20"), tr("opt.gf_105"), tr("opt.gf_104"),
            tr("opt.gf_103"), tr("opt.gf_bday"), tr("opt.gf_special")
        };
        M3Ui.showRadioDialog(this, c, tr("field.gacha_filter"), lbls, vals, config.gachaFilter, tr("btn.cancel"), (val, lbl) -> {
            config.gachaFilter = val;
            config.gachaAllBanners = "all".equals(val);
            saveAndPush(false, false);
            renderActiveTab();
        });
    }

    private void openGachaSortPicker() {
        String[] vals = {"newest", "oldest"};
        String[] lbls = {tr("opt.gs_newest"), tr("opt.gs_oldest")};
        M3Ui.showRadioDialog(this, c, tr("field.gacha_sort"), lbls, vals, config.gachaSortOrder, tr("btn.cancel"), (val, lbl) -> {
            config.gachaSortOrder = val;
            saveAndPush(false, false);
            renderActiveTab();
        });
    }

    private void openPinnedGachaPicker() {
        List<Integer> idList = new ArrayList<>();
        List<String> lblList = new ArrayList<>();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor cr = mdb.rawQuery("SELECT Id, OrderId, StartTime, GachaSeriesName FROM GachaSeries ORDER BY OrderId ASC, Id DESC", null)) {
                while (cr.moveToNext()) {
                    int id = cr.getInt(0);
                    int ord = cr.getInt(1);
                    String iso = M1ApiHandler.ticksToIso(cr.getLong(2));
                    String ym = iso.length() >= 7 ? iso.substring(0, 7).replace('-', '/') : "";
                    String name = M1ApiHandler.nonNull(cr.getString(3)).replace('\u00A0', ' ');
                    idList.add(id);
                    lblList.add(String.format(Locale.US, "#%03d [%s] %s", ord, ym, name));
                }
            } catch (Exception ignored) {}
        }
        int[] ids = new int[idList.size()];
        String[] labels = lblList.toArray(new String[0]);
        for (int i = 0; i < ids.length; i++) ids[i] = idList.get(i);

        M3Ui.showSearchablePickerDialog(
            this, c, tr("field.gacha_pin"), tr("field.gacha_search_ph"), tr("field.gacha_pin_none"),
            ids, labels, config.gachaPinSeriesId, tr("btn.cancel"), pickedId -> {
                config.gachaPinSeriesId = pickedId;
                saveAndPush(false, false);
                renderActiveTab();
            }
        );
    }

    private void openHomeBgmPicker() {
        String[] vals = {"v6", "v5"};
        String[] lbls = {tr("opt.bgm_v6"), tr("opt.bgm_v5")};
        M3Ui.showRadioDialog(this, c, tr("field.home_bgm"), lbls, vals, config.homeBgmMode, tr("btn.cancel"), (val, lbl) -> {
            config.homeBgmMode = val;
            saveAndPush(false, false);
            renderActiveTab();
        });
    }

    private void openUnlockModePicker() {
        String[] vals = {"1", "0"};
        String[] lbls = {tr("opt.unlock_all"), tr("opt.unlock_prog")};
        M3Ui.showRadioDialog(this, c, tr("field.unlock_mode"), lbls, vals, config.unlockAll ? "1" : "0", tr("btn.cancel"), (val, lbl) -> {
            config.unlockAll = "1".equals(val);
            saveAndPush(true, false);
            renderActiveTab();
        });
    }

    private void openConcurrencyPicker() {
        String[] vals = {"8", "16", "24", "32", "48"};
        String[] lbls = {tr("opt.conc_8"), tr("opt.conc_16"), tr("opt.conc_24"), tr("opt.conc_32"), tr("opt.conc_48")};
        M3Ui.showRadioDialog(this, c, tr("field.concurrency"), lbls, vals, String.valueOf(config.downloadConcurrency), tr("btn.cancel"), (val, lbl) -> {
            try { config.downloadConcurrency = Integer.parseInt(val); } catch (Exception ignored) {}
            saveAndPush(false, false);
            renderActiveTab();
        });
    }

    private void openAssetModePicker() {
        String[] vals = {"auto", "llpack", "lan", "dir", "remote"};
        String[] lbls = {
            tr("opt.asset_auto"), tr("opt.asset_llpack"), tr("opt.asset_lan"),
            tr("opt.asset_dir"), tr("opt.asset_remote")
        };
        M3Ui.showRadioDialog(this, c, tr("field.asset_mode"), lbls, vals, config.assetMode, tr("btn.cancel"), (val, lbl) -> {
            config.assetMode = val;
            saveAndPush(false, true);
            renderActiveTab();
        });
    }

    private void openProfileDialog() {
        String[] fl = {tr("field.player_name"), tr("field.comment")};
        String[] fv = {store.getPlayerName(), store.getComment()};
        M3Ui.showEditFieldsDialog(this, c, tr("card.profile"), fl, fv, null, tr("btn.update_profile"), tr("btn.cancel"), out -> {
            String n = out[0].trim();
            if (!n.isEmpty()) store.setKv("player_name", n);
            store.setKv("comment", out[1]);
            renderActiveTab();
            showSnack(tr("banner.saved"));
        });
    }

    private void openPathsDialog() {
        String[] fl = {tr("field.llpack_dir"), tr("field.lan_url"), tr("field.raw_dir"), tr("field.mirrors")};
        String[] fv = {config.llpackDir, config.lanUrl, config.rawDir, config.remoteMirrors};
        boolean[] multi = {false, false, false, true};
        M3Ui.showEditFieldsDialog(this, c, tr("btn.paths_mirrors"), fl, fv, multi, tr("btn.save_all"), tr("btn.cancel"), out -> {
            config.llpackDir = out[0].trim();
            config.lanUrl = out[1].trim();
            config.rawDir = out[2].trim();
            config.remoteMirrors = out[3].trim();
            saveAndPush(false, true);
            renderActiveTab();
            showSnack(tr("banner.saved"));
        });
    }

    private void confirmAndClearCache() {
        M3Ui.showConfirmDialog(this, c, tr("dlg.clear_cache_title"), tr("dlg.clear_cache_msg"),
            tr("btn.clear_cache"), tr("btn.cancel"), true, () -> {
                if (server != null) server.clearHotCache();
                showSnack(tr("banner.cache_cleared"));
            });
    }

    private void confirmAndImportSave() {
        M3Ui.showConfirmDialog(this, c, tr("dlg.import_title"), tr("dlg.import_msg"),
            tr("btn.import_save"), tr("btn.cancel"), false, () -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(Intent.createChooser(intent, tr("act.chooser_save_db")), REQ_FILE_PICK);
                } catch (Exception ignored) {}
            });
    }

    private void showLogsDialog() {
        List<String> lines = server != null ? server.getRecentLogsSnapshot() : null;
        String text;
        if (lines == null || lines.isEmpty()) {
            text = tr("dlg.logs_empty");
        } else {
            StringBuilder sb = new StringBuilder();
            for (String l : lines) sb.append(l).append('\n');
            text = sb.toString();
        }
        M3Ui.showLogViewerDialog(this, c, tr("btn.view_logs"), text, tr("btn.close"));
    }

    // ---- File & System Actions ----

    private boolean hasAllFilesAccess() {
        return Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
    }

    private void openAllFilesPermission() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } else {
                showSnack(tr("act.perm_not_needed"));
            }
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Exception ignored) {
                showSnack(tr("act.perm_manual"));
            }
        }
    }

    private void exportSaveDirectly() {
        new Thread(() -> {
            try {
                byte[] bytes = store.exportSaveDbBytes();
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                File outDir = new File(dlDir, "LinkLikeOffline");
                File outFile = new File(outDir, "linklike_save_" + stamp + ".db");
                try {
                    if (!outDir.exists()) outDir.mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                    }
                } catch (Exception scopedErr) {
                    File ext = getExternalFilesDir(null);
                    if (ext == null) ext = getFilesDir();
                    outFile = new File(ext, "linklike_save_" + stamp + ".db");
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                    }
                }
                final String msg = tr("act.export_ok", outFile.getAbsolutePath());
                runOnUiThread(() -> showSnack(msg));
            } catch (Exception e) {
                final String err = tr("act.export_failed", e.getMessage());
                runOnUiThread(() -> showSnack(err));
            }
        }).start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_PICK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            new Thread(() -> {
                boolean ok = false;
                try (InputStream in = getContentResolver().openInputStream(uri);
                     ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                    if (in != null) {
                        byte[] buf = new byte[16384];
                        int r;
                        while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
                        ok = store.importSaveDbBytes(bos.toByteArray());
                    }
                } catch (Exception ignored) {}
                final boolean imported = ok;
                runOnUiThread(() -> {
                    showSnack(tr(imported ? "banner.import_ok" : "banner.import_fail"));
                    if (imported) renderActiveTab();
                });
            }).start();
        }
    }

    private void saveAndPush(boolean invalidateCards, boolean reloadAssets) {
        config.save();
        if (invalidateCards && api != null) api.invalidateCardCache();
        if (reloadAssets && assets != null) {
            assets.clearRedirectCache();
            assets.reloadPackIndex();
        }
        NativeBridge.pushConfig(config);
    }

    private void showSnack(String msg) {
        if (snackHolder == null || snackView == null || msg == null) return;
        mainHandler.removeCallbacks(snackHideTask);
        snackView.setText(msg);
        snackHolder.setVisibility(View.VISIBLE);
        mainHandler.postDelayed(snackHideTask, 2600L);
    }

    // ---- Display Format Helpers ----

    private String getLanguageDisplayLabel() {
        String cur = config.language == null ? "auto" : config.language;
        if ("ja".equalsIgnoreCase(cur)) return tr("i18n.lang_ja");
        if ("en".equalsIgnoreCase(cur)) return tr("i18n.lang_en");
        if ("zh-CN".equalsIgnoreCase(cur)) return tr("i18n.lang_zh_cn");
        if ("zh-TW".equalsIgnoreCase(cur)) return tr("i18n.lang_zh_tw");
        String eff = i18n != null ? i18n.getLangDisplayName(i18n.getEffectiveLang()) : "";
        return eff.isEmpty() ? tr("i18n.lang_auto") : (tr("i18n.lang_auto") + " · " + eff);
    }

    private String getTimeDisplayLabel() {
        String mode = config.timeMode == null ? "fixed" : config.timeMode;
        if ("realtime".equalsIgnoreCase(mode)) return tr("opt.time_realtime");
        if ("custom".equalsIgnoreCase(mode)) {
            return (config.customDateTime != null && !config.customDateTime.isEmpty())
                ? config.customDateTime.replace('T', ' ') : tr("opt.time_custom");
        }
        return tr("opt.time_fixed");
    }

    private String getGachaFilterDisplayLabel() {
        return getOptLabelForValue(
            new String[]{"all", "latest20", "105", "104", "103", "birthday", "special"},
            new String[]{tr("opt.gf_all"), tr("opt.gf_latest20"), tr("opt.gf_105"), tr("opt.gf_104"),
                         tr("opt.gf_103"), tr("opt.gf_bday"), tr("opt.gf_special")},
            config.gachaFilter
        );
    }

    private String getPinnedGachaLabel() {
        if (config.gachaPinSeriesId <= 0 || store.master() == null) return tr("field.gacha_pin_none");
        try (Cursor cr = store.master().rawQuery(
                "SELECT OrderId, GachaSeriesName FROM GachaSeries WHERE Id=?",
                new String[]{String.valueOf(config.gachaPinSeriesId)})) {
            if (cr.moveToFirst()) {
                return "#" + cr.getInt(0) + " " + M1ApiHandler.nonNull(cr.getString(1)).replace('\u00A0', ' ');
            }
        } catch (Exception ignored) {}
        return String.valueOf(config.gachaPinSeriesId);
    }

    private String getAssetModeDisplayLabel() {
        return getOptLabelForValue(
            new String[]{"auto", "llpack", "lan", "dir", "remote"},
            new String[]{tr("opt.asset_auto"), tr("opt.asset_llpack"), tr("opt.asset_lan"),
                         tr("opt.asset_dir"), tr("opt.asset_remote")},
            config.assetMode
        );
    }

    private String getI18nStatsLine() {
        String eff = i18n != null ? i18n.getEffectiveLang() : "ja";
        int exact = 0, pat = 0;
        long hits = 0;
        try {
            JSONObject s = new JSONObject(NativeBridge.getI18nStatsJson());
            exact = s.optInt("exact_count", 0);
            pat = s.optInt("pattern_count", 0);
            hits = s.optLong("hits", 0);
        } catch (Exception ignored) {}
        return tr("i18n.stats_fmt", i18n != null ? i18n.getLangDisplayName(eff) : eff, exact, pat, hits);
    }

    private static String getOptLabelForValue(String[] vals, String[] lbls, String cur) {
        if (cur != null) {
            for (int i = 0; i < vals.length; i++) {
                if (vals[i].equalsIgnoreCase(cur)) return lbls[i];
            }
        }
        return lbls.length > 0 ? lbls[0] : "";
    }

    private static String fmtSz(long b) {
        if (b < 0) b = 0;
        if (b >= 1073741824L) return String.format(Locale.US, "%.2f GB", b / 1073741824.0);
        return String.format(Locale.US, "%.1f MB", b / 1048576.0);
    }

    private String fmtEta(long sec) {
        if (sec < 0) return "";
        if (sec < 60) return tr("pack.eta_sec", sec);
        long m = sec / 60;
        long r = sec % 60;
        return tr("pack.eta_min", m, String.format(Locale.US, "%02d", r));
    }
}
