package com.linklike.offline;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/**
 * Custom Application entrypoint injected via AndroidManifest.xml (v6.5.0).
 * Runs BEFORE UnityPlayerActivity boots Unity:
 *   1. Injects deterministic zero-PII DB domain seeds into Unity PlayerPrefs XML
 *   2. Extracts clean SQLCipher DBs + plaintext masterdata_ro.sqlite (with AssetSizes)
 *   3. Starts embedded loopback HTTP/1.1 server
 *   4. Initializes libv65hook.so native hooks & syncs ConfigStore switches via JNI
 */
public final class OfflineApplication extends Application {
    private static final String TAG = "LinkLikeBoot";
    private static volatile LocalHttpServer serverInstance;
    private static volatile I18nManager i18nInstance;
    private static volatile ConfigStore configInstance;
    private static volatile SaveStore storeInstance;
    private static volatile AssetRouteHandler assetHandlerInstance;
    private static volatile PackDownloadManager packDownloaderInstance;
    private static volatile M1ApiHandler apiHandlerInstance;
    private static volatile int activePort = ConfigStore.DEFAULT_PORT;

    public static int getActivePort() {
        return activePort;
    }

    public static I18nManager getI18n() {
        return i18nInstance;
    }

    public static ConfigStore getConfig() {
        return configInstance;
    }

    public static SaveStore getSaveStore() {
        return storeInstance;
    }

    public static AssetRouteHandler getAssetHandler() {
        return assetHandlerInstance;
    }

    public static PackDownloadManager getPackDownloader() {
        return packDownloaderInstance;
    }

    public static M1ApiHandler getApiHandler() {
        return apiHandlerInstance;
    }

    public static LocalHttpServer getServer() {
        return serverInstance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // Expand HttpURLConnection Keep-Alive socket pool BEFORE first network call for Gigabit parallel downloads
        System.setProperty("http.keepAlive", "true");
        System.setProperty("http.maxConnections", "64");
        try {
            bootstrap();
        } catch (Exception e) {
            Log.e(TAG, "Offline bootstrap failed: " + e, e);
        }
    }

    private void bootstrap() throws Exception {
        File extFiles = getExternalFilesDir(null);
        if (extFiles == null) extFiles = getFilesDir();
        File mDir = new File(extFiles, "M");
        File dDir = new File(extFiles, "D");
        if (!mDir.exists()) mDir.mkdirs();
        if (!dDir.exists()) dDir.mkdirs();

        File offlineDir = new File(getFilesDir(), "offline");
        if (!offlineDir.exists()) offlineDir.mkdirs();

        // 1. Load seeds.json & variant.json from APK assets/offline_init/
        String seedsText = readAssetText("offline_init/seeds.json");
        JSONObject seedsManifest = new JSONObject(seedsText);
        JSONObject domains = seedsManifest.getJSONObject("domains");

        String variant = "v650";
        int serverPort = ConfigStore.DEFAULT_PORT;
        String appVersion = "6.5.5";
        try {
            JSONObject vj = new JSONObject(readAssetText("offline_init/variant.json"));
            variant = vj.optString("variant", variant);
            serverPort = vj.optInt("port", serverPort);
            appVersion = vj.optString("app_version", appVersion);
        } catch (Exception ignored) {
        }
        activePort = serverPort;

        // 2. Inject fixed public seeds into Unity PlayerPrefs SharedPreferences (<pkg>.v2.playerprefs)
        String prefsName = getPackageName() + ".v2.playerprefs";
        SharedPreferences prefs = getSharedPreferences(prefsName, MODE_PRIVATE);
        SharedPreferences.Editor ed = prefs.edit();
        boolean prefsDirty = false;

        Iterator<String> it = domains.keys();
        while (it.hasNext()) {
            String domain = it.next();
            JSONObject d = domains.getJSONObject(domain);
            String rawKey = d.getString("prefs_key");
            String rawVal = d.getString("seed_b64");
            String encKey = unityEncode(rawKey);
            String encVal = unityEncode(rawVal);
            if (!prefs.contains(encKey)) {
                ed.putString(encKey, encVal);
                prefsDirty = true;
                Log.i(TAG, "Injected PlayerPrefs seed for domain=" + domain + " -> db=" + d.getString("db_filename"));
            }
        }
        // Always pin ResourceInitializer_LastCleanedVersion to current appVersion so files/D is never wiped
        String verKey = unityEncode("ResourceInitializer_LastCleanedVersion");
        String verVal = unityEncode(appVersion);
        if (!verVal.equals(prefs.getString(verKey, ""))) {
            ed.putString(verKey, verVal);
            prefsDirty = true;
        }
        if (prefsDirty) {
            ed.commit();
        }

        // 3. Extract SQLCipher DBs to files/M/ (force-refresh masterdata on master_revision bump!)
        boolean usePreloadedCatalog = new File(extFiles, ".preloaded_full").isFile();
        int masterRev = seedsManifest.optInt("master_revision", 1);
        String settingsFn = domains.getJSONObject("settings").getString("db_filename");
        String catalogFn = domains.getJSONObject("catalog").getString("db_filename");
        String masterFn = domains.getJSONObject("masterdata").getString("db_filename");

        extractAssetIfMissing("offline_init/M/" + settingsFn, new File(mDir, settingsFn));
        File resetCatalogMarker = new File(offlineDir, ".reset_catalog");
        if (resetCatalogMarker.isFile()) {
            new File(mDir, catalogFn + "-wal").delete();
            new File(mDir, catalogFn + "-shm").delete();
            new File(mDir, catalogFn + "-journal").delete();
            extractAssetForce(usePreloadedCatalog ? ("offline_init/M_preloaded/" + catalogFn) : ("offline_init/M/" + catalogFn), new File(mDir, catalogFn));
            resetCatalogMarker.delete();
            Log.i(TAG, "Reset catalog DB to clean state after hot-cache clear");
        } else if (usePreloadedCatalog) {
            extractAssetIfMissing("offline_init/M_preloaded/" + catalogFn, new File(mDir, catalogFn));
        } else {
            extractAssetIfMissing("offline_init/M/" + catalogFn, new File(mDir, catalogFn));
        }

        // Refresh BOTH encrypted M/<masterFn> and plaintext masterdata_ro.sqlite whenever master_revision changes
        File masterEnc = new File(mDir, masterFn);
        File masterRo = new File(offlineDir, "masterdata_ro.sqlite");
        File masterMarker = new File(offlineDir, ".master_rev_" + masterRev);
        if (!masterMarker.isFile() || !masterEnc.isFile() || !masterRo.isFile()) {
            extractAssetForce("offline_init/M/" + masterFn, masterEnc);
            extractAssetForce("offline_init/masterdata_ro.sqlite", masterRo);
            try (FileOutputStream fos = new FileOutputStream(masterMarker)) {
                fos.write((appVersion + ":rev" + masterRev).getBytes(StandardCharsets.UTF_8));
            }
            Log.i(TAG, "Refreshed masterdata DBs to revision " + masterRev);
        }

        // 4. Start embedded local HTTP server & 4-language locale manager
        ConfigStore config = new ConfigStore(this);
        config.applyVariantInfo(variant, serverPort, appVersion);
        configInstance = config;
        I18nManager i18n = new I18nManager(this, config);
        i18nInstance = i18n;
        SaveStore store = new SaveStore(this, masterRo);
        storeInstance = store;
        AssetRouteHandler assetHandler = new AssetRouteHandler(this, config, extFiles, i18n);
        assetHandlerInstance = assetHandler;
        PackDownloadManager packDownloader = new PackDownloadManager(assetHandler, config, i18n);
        packDownloaderInstance = packDownloader;
        assetHandler.setPackDownloader(packDownloader);
        M1ApiHandler apiHandler = new M1ApiHandler(store, config);
        apiHandlerInstance = apiHandler;

        serverInstance = new LocalHttpServer(this, serverPort, config, store, assetHandler, packDownloader, apiHandler, i18n);
        serverInstance.start();

        // 4b. Auto-present Offline Console welcome prompt once on brand-new installs with no local packs
        registerFirstLaunchGuide(config, assetHandler);

        // 5. Load libv65hook.so, install all v6.5 runtime hooks, and sync initial active language before Unity starts
        boolean hookOk = NativeBridge.init(this, config, store, assetHandler);
        i18n.syncToNative();
        Log.i(TAG, "OfflineApplication bootstrap complete [" + variant + " / " + getPackageName() +
              " / hooks=" + hookOk + " / lang=" + i18n.getEffectiveLang() + "]. Server on 127.0.0.1:" + serverPort);
    }

    private void registerFirstLaunchGuide(final ConfigStore config, final AssetRouteHandler assets) {
        if (config.welcomePromptShown) return;
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            private boolean scheduled = false;

            @Override public void onActivityCreated(Activity a, Bundle b) {}
            @Override public void onActivityStarted(Activity a) {}
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
            @Override public void onActivityDestroyed(Activity a) {}

            @Override
            public void onActivityResumed(final Activity activity) {
                if (scheduled || config.welcomePromptShown) return;
                if (activity instanceof OfflineConsoleActivity) return;
                if (!assets.needsFirstRunWelcome()) return;
                final View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
                if (decor == null) return;
                scheduled = true;
                final Runnable waitFocus = new Runnable() {
                    int tries = 0;

                    @Override
                    public void run() {
                        if (config.welcomePromptShown || activity.isFinishing() || activity.isDestroyed()) return;
                        // Wait until system notification permission dialog is dismissed and Unity Title screen has focus
                        if (!activity.hasWindowFocus()) {
                            if (++tries < 80) {
                                decor.postDelayed(this, 500L);
                            } else {
                                scheduled = false;
                            }
                            return;
                        }
                        if (!assets.needsFirstRunWelcome()) return;
                        config.welcomePromptShown = true;
                        config.save();
                        try {
                            Intent i = new Intent(activity, OfflineConsoleActivity.class);
                            i.putExtra("welcome", true);
                            i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            activity.startActivity(i);
                            Log.i(TAG, "Opened first-launch Offline Console welcome guide");
                        } catch (Throwable t) {
                            Log.w(TAG, "Failed launching first-run console guide: " + t);
                        }
                    }
                };
                decor.postDelayed(waitFocus, 900L);
            }
        });
    }

    private static String unityEncode(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    private String readAssetText(String assetPath) throws IOException {
        AssetManager am = getAssets();
        try (InputStream in = am.open(assetPath);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) baos.write(buf, 0, r);
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private void extractAssetIfMissing(String assetPath, File dst) throws IOException {
        if (dst.isFile() && dst.length() > 0) return;
        extractAssetForce(assetPath, dst);
    }

    private void extractAssetForce(String assetPath, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(dst.getAbsolutePath() + ".tmp");
        AssetManager am = getAssets();
        try (InputStream in = am.open(assetPath);
             FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
        }
        if (dst.exists()) dst.delete();
        if (!tmp.renameTo(dst)) {
            throw new IOException("Failed to move " + tmp + " -> " + dst);
        }
        Log.i(TAG, "Extracted " + assetPath + " -> " + dst + " (" + dst.length() + " B)");
    }
}
