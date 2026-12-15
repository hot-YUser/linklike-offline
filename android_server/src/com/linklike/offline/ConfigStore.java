package com.linklike.offline;

import android.content.Context;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

public final class ConfigStore {
    public static final int DEFAULT_PORT = 18492;
    public static final String RESOURCE_VERSION = "R2606100@MVUWvzmloZqHgjY6LMlGtcDXYQ==";
    public static final String SERVER_DATE_ISO = "2026-06-30T02:00:00Z";
    public static final String ENDLESS_DATE_ISO = "9999-12-30T14:59:59Z";
    public static final String DEFAULT_REMOTE_MIRROR = "https://github.com/hot-YUser/linklike-offline/releases/download/v6.5-assets";
    private static final long DOTNET_EPOCH_TICKS = 621355968000000000L;
    private static final long FIXED_CLOSING_UTC_MS = 1782784800000L; // 2026-06-30T02:00:00Z (11:00 JST / 10:00 UTC+8)
    private static final int CURRENT_CONFIG_VERSION = 4;

    private final File configFile;

    // Build identity (read from assets/offline_init/variant.json)
    public volatile String variant = "v650";
    public volatile int serverPort = DEFAULT_PORT;
    public volatile String appVersion = "6.5.4";
    public volatile String packageId = "com.oddno.lovelive";

    // Language & translator preview
    public volatile String language = "auto"; // auto | ja | en | zh-CN | zh-TW
    public volatile boolean translatorCollectMissing = false;

    // Asset routing & high-speed downloader
    public volatile String assetMode = "auto"; // auto | llpack | lan | dir | remote
    public volatile String lanUrl = "";
    public volatile String llpackDir = "/sdcard/Download/LinkLikeOffline";
    public volatile String rawDir = "/sdcard/Download/LinkLikeOffline/D";
    public volatile boolean remoteAutoDownload = true;
    public volatile boolean autoPromotePacks = true;
    public volatile int downloadConcurrency = 32; // Parallel Range workers (8 | 16 | 24 | 32 | 48)
    public volatile boolean welcomePromptShown = false;
    public volatile String remoteMirrors = DEFAULT_REMOTE_MIRROR;

    // Gameplay & archival mode
    public volatile boolean unlockAll = true;
    public volatile boolean maxAllLevels = true;
    public volatile boolean gachaAllBanners = true;
    public volatile String gachaFilter = "all"; // all | latest20 | 105 | 104 | 103 | birthday | special
    public volatile String gachaSortOrder = "newest"; // newest | oldest
    public volatile int gachaPinSeriesId = 0;
    public volatile boolean missionsDefaultCompleted = true;
    public volatile boolean hideRedBadges = true;

    // Clock & date mode (fixed = closing day 2026/06/30 10:00 UTC+8, realtime = live device clock, custom = user-picked)
    public volatile String timeMode = "fixed"; // fixed | realtime | custom
    public volatile String customDateTime = "2026-06-30T10:00"; // local yyyy-MM-dd'T'HH:mm
    private volatile long customAnchorWallMs = System.currentTimeMillis();

    // Header fused layout toggles (live-updatable)
    public volatile boolean headerShowChapterRank = true;
    public volatile boolean headerShowBgmPlayer = true;
    public volatile boolean headerShowHelp = true;
    public volatile boolean headerShowOfflineBadge = true;
    public volatile boolean headerShowJewel = false;
    public volatile boolean headerOfflineBadgeOpensConsole = true;

    // Home & system flow toggles
    public volatile boolean showBeginnerMission = true;
    public volatile boolean enableLoginBonus = false;
    public volatile String homeBgmMode = "v6"; // "v6" (65-track player) | "v5" (seasonal auto BGM)
    public volatile boolean showMovieDownloadSize = false;
    public volatile boolean disableVolumeAutoProtect = true;

    // Title menu toggles
    public volatile boolean titleShowCredits = true;
    public volatile boolean titleShowCopyright = true;
    public volatile boolean titleShowClearCache = true;
    public volatile boolean titleShowImportantNotice = false;
    public volatile boolean titleShowRefundInfo = false;
    public volatile boolean titleShowLegacyOnlineButtons = false;

    public ConfigStore(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "offline");
        if (!dir.exists()) dir.mkdirs();
        this.configFile = new File(dir, "config.json");
        this.packageId = ctx.getPackageName();
        load();
    }

    public void applyVariantInfo(String variant, int port, String appVersion) {
        if (variant != null && !variant.isEmpty()) this.variant = variant;
        if (port > 0) this.serverPort = port;
        if (appVersion != null && !appVersion.isEmpty()) this.appVersion = appVersion;
    }

    public List<String> getRemoteMirrorList() {
        List<String> out = new ArrayList<>();
        String raw = this.remoteMirrors;
        if (raw != null && !raw.trim().isEmpty()) {
            for (String line : raw.split("[\\r\\n]+")) {
                String u = line.trim();
                while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    out.add(u);
                }
            }
        }
        return out;
    }

    public void resetCustomTimeAnchor() {
        this.customAnchorWallMs = System.currentTimeMillis();
    }

    public long getEffectiveServerUtcMs() {
        String mode = this.timeMode == null ? "fixed" : this.timeMode;
        if ("realtime".equalsIgnoreCase(mode)) {
            return System.currentTimeMillis();
        }
        if ("custom".equalsIgnoreCase(mode) && customDateTime != null && !customDateTime.isEmpty()) {
            try {
                String norm = customDateTime.trim().replace(' ', 'T');
                String pattern = norm.length() >= 19 ? "yyyy-MM-dd'T'HH:mm:ss" : "yyyy-MM-dd'T'HH:mm";
                SimpleDateFormat fmt = new SimpleDateFormat(pattern, Locale.US);
                fmt.setTimeZone(TimeZone.getDefault());
                Date d = fmt.parse(norm);
                if (d != null) {
                    long elapsed = Math.max(0L, System.currentTimeMillis() - customAnchorWallMs);
                    return d.getTime() + elapsed;
                }
            } catch (Exception ignored) {
            }
        }
        return FIXED_CLOSING_UTC_MS;
    }

    public String getEffectiveServerDateIso() {
        long ms = getEffectiveServerUtcMs();
        if (ms == FIXED_CLOSING_UTC_MS) return SERVER_DATE_ISO;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(ms));
    }

    public long getEffectiveServerUtcTicks() {
        return DOTNET_EPOCH_TICKS + getEffectiveServerUtcMs() * 10000L;
    }

    public synchronized void load() {
        if (!configFile.isFile()) {
            save();
            return;
        }
        boolean migrated = false;
        try (FileInputStream fis = new FileInputStream(configFile)) {
            byte[] buf = new byte[(int) configFile.length()];
            int n = fis.read(buf);
            if (n > 0) {
                JSONObject o = new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
                int ver = o.optInt("configVersion", 1);
                assetMode = o.optString("assetMode", "auto");
                lanUrl = o.optString("lanUrl", "");
                llpackDir = o.optString("llpackDir", "/sdcard/Download/LinkLikeOffline");
                rawDir = o.optString("rawDir", "/sdcard/Download/LinkLikeOffline/D");
                remoteAutoDownload = o.optBoolean("remoteAutoDownload", true);
                autoPromotePacks = o.optBoolean("autoPromotePacks", true);
                downloadConcurrency = Math.max(4, Math.min(64, o.optInt("downloadConcurrency", 32)));
                welcomePromptShown = o.optBoolean("welcomePromptShown", false);
                remoteMirrors = o.optString("remoteMirrors", DEFAULT_REMOTE_MIRROR);
                if (ver < 4) {
                    if (remoteMirrors == null || remoteMirrors.trim().isEmpty()) {
                        remoteMirrors = DEFAULT_REMOTE_MIRROR;
                    } else if (remoteMirrors.contains("/releases/download/v6.5.1-assets")) {
                        remoteMirrors = remoteMirrors.replace("/releases/download/v6.5.1-assets", "/releases/download/v6.5-assets");
                    }
                    remoteAutoDownload = true;
                    migrated = true;
                }
                unlockAll = o.optBoolean("unlockAll", true);
                maxAllLevels = o.optBoolean("maxAllLevels", true);
                if (ver < 2) {
                    // v6.5 rev2 default migration: show all 215 historical Gacha banners by default
                    gachaAllBanners = true;
                    gachaFilter = "all";
                    migrated = true;
                } else {
                    gachaAllBanners = o.optBoolean("gachaAllBanners", true);
                    gachaFilter = o.optString("gachaFilter", gachaAllBanners ? "all" : "latest20");
                }
                gachaSortOrder = o.optString("gachaSortOrder", "newest");
                gachaPinSeriesId = o.optInt("gachaPinSeriesId", 0);
                missionsDefaultCompleted = o.optBoolean("missionsDefaultCompleted", true);
                hideRedBadges = o.optBoolean("hideRedBadges", true);
                timeMode = o.optString("timeMode", "fixed");
                customDateTime = o.optString("customDateTime", "2026-06-30T10:00");

                headerShowChapterRank = o.optBoolean("headerShowChapterRank", true);
                headerShowBgmPlayer = o.optBoolean("headerShowBgmPlayer", true);
                headerShowHelp = o.optBoolean("headerShowHelp", true);
                headerShowOfflineBadge = o.optBoolean("headerShowOfflineBadge", true);
                headerShowJewel = o.optBoolean("headerShowJewel", false);
                headerOfflineBadgeOpensConsole = o.optBoolean("headerOfflineBadgeOpensConsole", true);

                showBeginnerMission = o.optBoolean("showBeginnerMission", true);
                enableLoginBonus = o.optBoolean("enableLoginBonus", false);
                homeBgmMode = o.optString("homeBgmMode", "v6");
                showMovieDownloadSize = o.optBoolean("showMovieDownloadSize", false);
                disableVolumeAutoProtect = o.optBoolean("disableVolumeAutoProtect", true);

                titleShowCredits = o.optBoolean("titleShowCredits", true);
                titleShowCopyright = o.optBoolean("titleShowCopyright", true);
                titleShowClearCache = o.optBoolean("titleShowClearCache", true);
                titleShowImportantNotice = o.optBoolean("titleShowImportantNotice", false);
                titleShowRefundInfo = o.optBoolean("titleShowRefundInfo", false);
                titleShowLegacyOnlineButtons = o.optBoolean("titleShowLegacyOnlineButtons", false);
                language = o.optString("language", "auto");
                translatorCollectMissing = o.optBoolean("translatorCollectMissing", false);
            }
        } catch (Exception ignored) {
        }
        if (migrated) save();
    }

    public synchronized void save() {
        try {
            JSONObject o = new JSONObject();
            o.put("configVersion", CURRENT_CONFIG_VERSION);
            o.put("assetMode", assetMode);
            o.put("lanUrl", lanUrl);
            o.put("llpackDir", llpackDir);
            o.put("rawDir", rawDir);
            o.put("remoteAutoDownload", remoteAutoDownload);
            o.put("autoPromotePacks", autoPromotePacks);
            o.put("downloadConcurrency", downloadConcurrency);
            o.put("welcomePromptShown", welcomePromptShown);
            o.put("remoteMirrors", remoteMirrors);
            o.put("unlockAll", unlockAll);
            o.put("maxAllLevels", maxAllLevels);
            o.put("gachaAllBanners", !"latest20".equalsIgnoreCase(gachaFilter));
            o.put("gachaFilter", gachaFilter);
            o.put("gachaSortOrder", gachaSortOrder);
            o.put("gachaPinSeriesId", gachaPinSeriesId);
            o.put("missionsDefaultCompleted", missionsDefaultCompleted);
            o.put("hideRedBadges", hideRedBadges);
            o.put("timeMode", timeMode);
            o.put("customDateTime", customDateTime);

            o.put("headerShowChapterRank", headerShowChapterRank);
            o.put("headerShowBgmPlayer", headerShowBgmPlayer);
            o.put("headerShowHelp", headerShowHelp);
            o.put("headerShowOfflineBadge", headerShowOfflineBadge);
            o.put("headerShowJewel", headerShowJewel);
            o.put("headerOfflineBadgeOpensConsole", headerOfflineBadgeOpensConsole);

            o.put("showBeginnerMission", showBeginnerMission);
            o.put("enableLoginBonus", enableLoginBonus);
            o.put("homeBgmMode", homeBgmMode);
            o.put("showMovieDownloadSize", showMovieDownloadSize);
            o.put("disableVolumeAutoProtect", disableVolumeAutoProtect);

            o.put("titleShowCredits", titleShowCredits);
            o.put("titleShowCopyright", titleShowCopyright);
            o.put("titleShowClearCache", titleShowClearCache);
            o.put("titleShowImportantNotice", titleShowImportantNotice);
            o.put("titleShowRefundInfo", titleShowRefundInfo);
            o.put("titleShowLegacyOnlineButtons", titleShowLegacyOnlineButtons);
            o.put("language", language);
            o.put("translatorCollectMissing", translatorCollectMissing);

            try (FileOutputStream fos = new FileOutputStream(configFile)) {
                fos.write(o.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
        NativeBridge.pushConfig(this);
    }
}
