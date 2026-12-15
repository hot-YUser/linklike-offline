package com.linklike.offline;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * JNI bridge between embedded Java offline server/console and libv65hook.so.
 */
public final class NativeBridge {
    private static final String TAG = "LinkLikeV65Bridge";

    private static volatile boolean loaded = false;
    private static volatile boolean hooked = false;
    private static volatile Context appContext = null;
    private static volatile SaveStore saveStore = null;
    private static volatile AssetRouteHandler assetHandler = null;

    private NativeBridge() {}

    public static synchronized boolean init(Context ctx, ConfigStore config, SaveStore store, AssetRouteHandler assets) {
        appContext = ctx.getApplicationContext();
        saveStore = store;
        assetHandler = assets;
        if (!loaded) {
            try {
                // Preload libil2cpp.so so inline hooks install cleanly before UnityPlayerActivity boots
                System.loadLibrary("il2cpp");
            } catch (Throwable t) {
                Log.w(TAG, "Preload libil2cpp.so note: " + t.getMessage());
            }
            try {
                System.loadLibrary("v65hook");
                loaded = true;
            } catch (Throwable t) {
                Log.e(TAG, "Failed to load libv65hook.so: " + t, t);
                return false;
            }
        }
        pushConfig(config);
        if (!hooked) {
            try {
                hooked = nativeInit();
                Log.i(TAG, "nativeInit result=" + hooked);
            } catch (Throwable t) {
                Log.e(TAG, "nativeInit threw: " + t, t);
            }
        }
        return hooked;
    }

    public static boolean isHooked() {
        return hooked;
    }

    public static void pushConfig(ConfigStore c) {
        if (!loaded || c == null) return;
        try {
            nativeUpdateConfig(
                c.headerShowChapterRank,
                c.headerShowBgmPlayer,
                c.headerShowHelp,
                c.headerShowOfflineBadge,
                c.headerShowJewel,
                c.headerOfflineBadgeOpensConsole,
                c.showBeginnerMission,
                c.enableLoginBonus,
                "v5".equalsIgnoreCase(c.homeBgmMode),
                c.showMovieDownloadSize,
                c.disableVolumeAutoProtect,
                c.hideRedBadges,
                c.titleShowCredits,
                c.titleShowCopyright,
                c.titleShowClearCache,
                c.titleShowImportantNotice,
                c.titleShowRefundInfo,
                c.titleShowLegacyOnlineButtons,
                c.gachaPinSeriesId,
                "oldest".equalsIgnoreCase(c.gachaSortOrder),
                c.getEffectiveServerUtcTicks()
            );
        } catch (Throwable t) {
            Log.e(TAG, "nativeUpdateConfig error: " + t, t);
        }
    }

    public static void reloadI18n(String lang, String exactPath, String patternPath, boolean collectMissing) {
        if (!loaded) return;
        try {
            nativeReloadI18n(
                lang != null ? lang : "ja",
                exactPath != null ? exactPath : "",
                patternPath != null ? patternPath : "",
                collectMissing
            );
        } catch (Throwable t) {
            Log.e(TAG, "nativeReloadI18n error: " + t, t);
        }
    }

    public static String exportMissingStringsJson() {
        if (!loaded) return "{}";
        try {
            String res = nativeExportMissingJson();
            return res != null ? res : "{}";
        } catch (Throwable t) {
            Log.e(TAG, "nativeExportMissingJson error: " + t, t);
            return "{}";
        }
    }

    public static String getI18nStatsJson() {
        if (!loaded) return "{}";
        try {
            String res = nativeGetI18nStats();
            return res != null ? res : "{}";
        } catch (Throwable t) {
            Log.e(TAG, "nativeGetI18nStats error: " + t, t);
            return "{}";
        }
    }

    /** Called from libv65hook.so when user taps TitleMenu / SettingMenu / OFF-LINE badge. */
    public static void openOfflineConsole() {
        final Context ctx = appContext;
        if (ctx == null) return;
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Intent i = new Intent(ctx, OfflineConsoleActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                ctx.startActivity(i);
            } catch (Throwable t) {
                Log.e(TAG, "Failed to launch OfflineConsoleActivity: " + t, t);
            }
        });
    }

    /** Called from libv65hook.so to resolve exact byte size of any catalog asset by Hailstorm CRC64. */
    public static long getAssetSizeByCrc(long crc) {
        SaveStore st = saveStore;
        if (st == null || crc == 0L) return -1L;
        SQLiteDatabase mdb = st.master();
        if (mdb == null) return -1L;
        try (Cursor c = mdb.rawQuery("SELECT S FROM AssetSizes WHERE L=? LIMIT 1", new String[]{String.valueOf(crc)})) {
            if (c.moveToFirst()) return c.getLong(0);
        } catch (Exception ignored) {
        }
        return -1L;
    }

    /** Called from libv65hook.so to lazily extract a deferred raw asset (e.g. Gacha .usm) to files/D. */
    public static String ensureAssetCachedByCrc(long crc) {
        SaveStore st = saveStore;
        AssetRouteHandler ah = assetHandler;
        if (st == null || ah == null || crc == 0L) return "";
        SQLiteDatabase mdb = st.master();
        if (mdb == null) return "";
        try (Cursor c = mdb.rawQuery("SELECT N, R FROM AssetSizes WHERE L=? LIMIT 1", new String[]{String.valueOf(crc)})) {
            if (c.moveToFirst()) {
                String name = c.getString(0);
                int resType = c.getInt(1);
                return ah.ensureCachedToDisk(name, resType);
            }
        } catch (Exception e) {
            Log.w(TAG, "ensureAssetCachedByCrc failed for crc=" + crc + ": " + e);
        }
        return "";
    }

    private static native boolean nativeInit();

    private static native void nativeReloadI18n(
        String lang,
        String exactPath,
        String patternPath,
        boolean collectMissing
    );

    private static native String nativeExportMissingJson();

    private static native String nativeGetI18nStats();

    private static native void nativeUpdateConfig(
        boolean headerShowChapterRank,
        boolean headerShowBgmPlayer,
        boolean headerShowHelp,
        boolean headerShowOfflineBadge,
        boolean headerShowJewel,
        boolean headerOfflineBadgeOpensCon,
        boolean showBeginnerMission,
        boolean enableLoginBonus,
        boolean homeBgmUseV5,
        boolean showMovieDownloadSize,
        boolean disableVolumeAutoProtect,
        boolean hideRedBadges,
        boolean titleShowCredits,
        boolean titleShowCopyright,
        boolean titleShowClearCache,
        boolean titleShowImportantNotice,
        boolean titleShowRefundInfo,
        boolean titleShowLegacyOnlineButtons,
        int gachaPinSeriesId,
        boolean gachaSortOldestFirst,
        long serverUtcTicks
    );
}
