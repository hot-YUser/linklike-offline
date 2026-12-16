package com.linklike.offline;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight zero-dependency embedded HTTP/1.1 loopback server for Link! Like! v6.5.0.
 * Handles:
 *   - /v1/*                    -> OpenAPI JSON endpoints + safe fallback & ring logging
 *   - /android/*, /raw/*       -> Three-mode asset router (llpack / LAN / dir)
 *   - /web/*                   -> Offline web stubs
 *   - /ui, /_offline/*         -> v6.5 Ultimate Offline Console (in-app WebView & desktop browser)
 */
public final class LocalHttpServer {
    private static final String TAG = "LinkLikeHTTP";
    private static final int MAX_LOGS = 200;

    private final Context ctx;
    private final int port;
    private final ConfigStore config;
    private final SaveStore store;
    private final AssetRouteHandler assets;
    private final PackDownloadManager packDownloader;
    private final M1ApiHandler api;
    private final I18nManager i18n;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Deque<String> recentLogs = new ArrayDeque<>();
    private volatile boolean running;
    private ServerSocket serverSocket;

    public LocalHttpServer(Context ctx, int port, ConfigStore config, SaveStore store,
                           AssetRouteHandler assets, PackDownloadManager packDownloader, M1ApiHandler api,
                           I18nManager i18n) {
        this.ctx = ctx;
        this.port = port;
        this.config = config;
        this.store = store;
        this.assets = assets;
        this.packDownloader = packDownloader;
        this.api = api;
        this.i18n = i18n;
    }

    private String tr(String key, Object... args) {
        return i18n != null ? i18n.t(key, args) : key;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        Thread acceptThread = new Thread(this::acceptLoop, "LinkLike-HTTP-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket(port, 64, InetAddress.getByName("127.0.0.1"));
            serverSocket.setReuseAddress(true);
            Log.i(TAG, "Listening on http://127.0.0.1:" + port);
            while (running) {
                Socket sock = serverSocket.accept();
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(30000);
                pool.execute(() -> handleConnection(sock));
            }
        } catch (Exception e) {
            Log.e(TAG, "Accept loop error: " + e, e);
        }
    }

    public void addLog(String line) {
        synchronized (recentLogs) {
            if (recentLogs.size() >= MAX_LOGS) recentLogs.removeFirst();
            recentLogs.addLast(line);
        }
    }

    public java.util.List<String> getRecentLogsSnapshot() {
        synchronized (recentLogs) {
            return new java.util.ArrayList<>(recentLogs);
        }
    }

    private void handleConnection(Socket sock) {
        try (Socket s = sock) {
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 32768);
            OutputStream out = new java.io.BufferedOutputStream(s.getOutputStream(), 65536);

            while (running) {
                String reqLine = readLine(in);
                if (reqLine == null || reqLine.isEmpty()) return;
                String[] parts = reqLine.split(" ");
                if (parts.length < 2) return;
                String method = parts[0].trim();
                String rawTarget = parts[1].trim();
                String httpVer = parts.length >= 3 ? parts[2].trim() : "HTTP/1.1";
                int qIdx = rawTarget.indexOf('?');
                String path = qIdx >= 0 ? rawTarget.substring(0, qIdx) : rawTarget;
                String query = qIdx >= 0 ? rawTarget.substring(qIdx + 1) : "";

                Map<String, String> headers = new HashMap<>();
                String hLine;
                while ((hLine = readLine(in)) != null && !hLine.isEmpty()) {
                    int c = hLine.indexOf(':');
                    if (c > 0) {
                        headers.put(hLine.substring(0, c).trim().toLowerCase(Locale.US), hLine.substring(c + 1).trim());
                    }
                }

                String connHdr = headers.get("connection");
                boolean keepAlive = !"HTTP/1.0".equalsIgnoreCase(httpVer)
                    && (connHdr == null || !"close".equalsIgnoreCase(connHdr));

                byte[] bodyBytes = new byte[0];
                String cl = headers.get("content-length");
                if (cl != null) {
                    int len = Integer.parseInt(cl);
                    if (len > 0 && len < 16 * 1024 * 1024) {
                        bodyBytes = new byte[len];
                        int read = 0;
                        while (read < len) {
                            int r = in.read(bodyBytes, read, len - read);
                            if (r <= 0) return;
                            read += r;
                        }
                    }
                }

                // Route 1: Asset requests (/android/... or /raw/...)
                if (path.startsWith("/android/") || path.startsWith("/raw/")) {
                    int res = assets.handle(method, path, headers.get("range"), keepAlive, out);
                    if (res == 0) {
                        addLog("ASSET 404 " + method + " " + path);
                        Log.w(TAG, "[ASSET 404] " + method + " " + path);
                        writeResponse(out, 404, "application/octet-stream", new byte[0], null, keepAlive);
                    } else {
                        addLog("ASSET OK " + method + " " + path);
                        if (res == 2) keepAlive = false;
                    }
                    if (!keepAlive) return;
                    continue;
                }

                // Route 2: OpenAPI /v1/*
                if (path.startsWith("/v1/")) {
                    JSONObject reqJson = new JSONObject();
                    if (bodyBytes.length > 0) {
                        String bs = new String(bodyBytes, StandardCharsets.UTF_8).trim();
                        if (bs.startsWith("{")) {
                            try { reqJson = new JSONObject(bs); } catch (Exception ignored) {}
                        }
                    }
                    String resBody = null;
                    boolean fallback = false;
                    try {
                        resBody = api.handleRaw(path, reqJson);
                    } catch (Exception e) {
                        Log.e(TAG, "API error on " + path + ": " + e, e);
                        addLog("API ERR " + path + " -> " + e.getMessage());
                        resBody = "{}";
                    }
                    if (resBody == null) {
                        fallback = true;
                        resBody = "{}";
                    }
                    addLog((fallback ? "API FALLBACK " : "API OK ") + method + " " + path);
                    Log.i(TAG, (fallback ? "[FALLBACK] " : "[OK] ") + method + " " + path);
                    byte[] payload = resBody.getBytes(StandardCharsets.UTF_8);
                    writeResponse(out, 200, "application/json; charset=utf-8", payload, CommonHeaders.build(store, config), keepAlive);
                    if (!keepAlive) return;
                    continue;
                }

                // Route 3: Local management UI & debug endpoints
                if (path.equals("/ui") || path.equals("/")) {
                    Map<String, String> qp = parseForm(query);
                    writeResponse(out, 200, "text/html; charset=utf-8",
                        renderUiHtml(qp).getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/i18n_set") && "POST".equalsIgnoreCase(method)) {
                    Map<String, String> f = parseForm(query + "&" + new String(bodyBytes, StandardCharsets.UTF_8));
                    String lang = f.getOrDefault("lang", "auto");
                    config.language = lang;
                    config.save();
                    if (i18n != null) i18n.syncToNative();
                    String eff = i18n != null ? i18n.getEffectiveLang() : lang;
                    addLog("Language set to " + lang + " (effective=" + eff + ")");
                    if ("1".equals(f.get("json"))) {
                        JSONObject ro = new JSONObject();
                        ro.put("ok", true);
                        ro.put("language", config.language);
                        ro.put("effective_language", eff);
                        writeResponse(out, 200, "application/json; charset=utf-8", ro.toString().getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    } else {
                        writeResponse(out, 302, "text/plain", "OK".getBytes(StandardCharsets.UTF_8), mapOf("Location", "/ui?langsaved=1"), keepAlive);
                    }
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/i18n_reload") && "POST".equalsIgnoreCase(method)) {
                    Map<String, String> f = parseForm(query + "&" + new String(bodyBytes, StandardCharsets.UTF_8));
                    if (i18n != null) i18n.syncToNative();
                    String eff = i18n != null ? i18n.getEffectiveLang() : config.language;
                    int extCnt = i18n != null ? i18n.getLastExternalOverrides() : 0;
                    addLog("Reloaded i18n (effective=" + eff + ", extOverrides=" + extCnt + ")");
                    if ("1".equals(f.get("json"))) {
                        JSONObject ro = new JSONObject();
                        ro.put("ok", true);
                        ro.put("effective_language", eff);
                        ro.put("external_overrides", extCnt);
                        writeResponse(out, 200, "application/json; charset=utf-8", ro.toString().getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    } else {
                        writeResponse(out, 302, "text/plain", "OK".getBytes(StandardCharsets.UTF_8), mapOf("Location", "/ui?reloaded=1"), keepAlive);
                    }
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/i18n_export_missing") && "POST".equalsIgnoreCase(method)) {
                    Map<String, String> f = parseForm(query + "&" + new String(bodyBytes, StandardCharsets.UTF_8));
                    String[] expRes = i18n != null ? i18n.exportMissingToFile() : new String[]{"0", ""};
                    addLog("Exported " + expRes[0] + " missing strings -> " + expRes[1]);
                    if ("1".equals(f.get("json"))) {
                        JSONObject ro = new JSONObject();
                        ro.put("ok", true);
                        ro.put("count", Integer.parseInt(expRes[0]));
                        ro.put("path", expRes[1]);
                        writeResponse(out, 200, "application/json; charset=utf-8", ro.toString().getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    } else {
                        String loc = "/ui?exported=" + expRes[0] + "&export_path=" + java.net.URLEncoder.encode(expRes[1], "UTF-8");
                        writeResponse(out, 302, "text/plain", "OK".getBytes(StandardCharsets.UTF_8), mapOf("Location", loc), keepAlive);
                    }
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/config") && "POST".equalsIgnoreCase(method)) {
                    handleUpdateConfig(new String(bodyBytes, StandardCharsets.UTF_8));
                    writeResponse(out, 302, "text/plain", "Saved".getBytes(StandardCharsets.UTF_8), mapOf("Location", "/ui?saved=1"), keepAlive);
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/profile") && "POST".equalsIgnoreCase(method)) {
                    handleUpdateProfile(new String(bodyBytes, StandardCharsets.UTF_8));
                    writeResponse(out, 302, "text/plain", "Saved".getBytes(StandardCharsets.UTF_8), mapOf("Location", "/ui?saved=1"), keepAlive);
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/clear_cache") && "POST".equalsIgnoreCase(method)) {
                    int removed = clearHotCache();
                    addLog("Cleared hot cache files: " + removed);
                    writeResponse(out, 302, "text/plain", "Cleared".getBytes(StandardCharsets.UTF_8), mapOf("Location", "/ui?saved=1"), keepAlive);
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/save_export") && "GET".equalsIgnoreCase(method)) {
                    try {
                        byte[] dbBytes = store.exportSaveDbBytes();
                        Map<String, String> extra = new HashMap<>();
                        extra.put("Content-Disposition", "attachment; filename=\"linklike_v65_save.db\"");
                        writeResponse(out, 200, "application/octet-stream", dbBytes, extra, keepAlive);
                    } catch (Exception e) {
                        writeResponse(out, 500, "text/plain", ("Export failed: " + e.getMessage()).getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    }
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/save_import") && "POST".equalsIgnoreCase(method)) {
                    byte[] rawDb = extractUploadedSqlite(bodyBytes, headers.get("content-type"));
                    boolean ok = store.importSaveDbBytes(rawDb);
                    if (ok) api.invalidateCardCache();
                    addLog(ok ? "Imported player_save.db (" + rawDb.length + " bytes)" : "Import player_save.db FAILED (invalid SQLite)");
                    if (headers.get("content-type") != null && headers.get("content-type").contains("multipart/form-data")) {
                        writeResponse(out, 302, "text/plain", (ok ? "Imported" : "Failed").getBytes(StandardCharsets.UTF_8),
                            mapOf("Location", "/ui?import=" + (ok ? "ok" : "fail")), keepAlive);
                    } else {
                        writeResponse(out, ok ? 200 : 400, "application/json", ("{\"ok\":" + ok + "}").getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    }
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/health") || path.equals("/_offline/status")) {
                    writeResponse(out, 200, "application/json; charset=utf-8",
                        buildStatusJson().toString(2).getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/packs_status")) {
                    writeResponse(out, 200, "application/json; charset=utf-8",
                        packDownloader.buildPacksStatusJson().toString().getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/pack_download") && "POST".equalsIgnoreCase(method)) {
                    Map<String, String> f = parseForm(query + "&" + new String(bodyBytes, StandardCharsets.UTF_8));
                    boolean ok = false;
                    int added = 0;
                    if (f.containsKey("group") && !f.get("group").isEmpty()) {
                        added = packDownloader.enqueueGroup(f.get("group"));
                        ok = true;
                        addLog("Queued pack group=" + f.get("group") + " (" + added + " packs)");
                    } else if (f.containsKey("id")) {
                        try {
                            int id = Integer.parseInt(f.get("id"));
                            ok = packDownloader.enqueuePack(id);
                            if (ok) { added = 1; addLog("Queued pack id=" + id); }
                        } catch (Exception ignored) {}
                    }
                    String resp = "{\"ok\":" + ok + ",\"added\":" + added + "}";
                    writeResponse(out, 200, "application/json; charset=utf-8", resp.getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/pack_cancel") && "POST".equalsIgnoreCase(method)) {
                    packDownloader.cancelAll();
                    addLog("Cancelled pack download queue");
                    writeResponse(out, 200, "application/json; charset=utf-8", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/pack_delete") && "POST".equalsIgnoreCase(method)) {
                    Map<String, String> f = parseForm(query + "&" + new String(bodyBytes, StandardCharsets.UTF_8));
                    boolean ok = false;
                    if (f.containsKey("id")) {
                        try {
                            int id = Integer.parseInt(f.get("id"));
                            ok = packDownloader.deleteLocalPack(id);
                            addLog("Deleted local pack id=" + id + " ok=" + ok);
                        } catch (Exception ignored) {}
                    }
                    writeResponse(out, 200, "application/json; charset=utf-8", ("{\"ok\":" + ok + "}").getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    if (!keepAlive) return;
                    continue;
                }
                if (path.equals("/_offline/logs")) {
                    JSONArray arr = new JSONArray();
                    synchronized (recentLogs) {
                        for (String l : recentLogs) arr.put(l);
                    }
                    JSONObject info = new JSONObject();
                    info.put("asset_status", assets.getStatusSummary());
                    info.put("asset_mode", config.assetMode);
                    info.put("lan_url", config.lanUrl);
                    info.put("unlock_all", config.unlockAll);
                    info.put("hooks_active", NativeBridge.isHooked());
                    info.put("logs", arr);
                    writeResponse(out, 200, "application/json; charset=utf-8", info.toString(2).getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    if (!keepAlive) return;
                    continue;
                }

                // Route 4: Offline web fallback
                if (path.startsWith("/web")) {
                    String html = "<!doctype html><meta charset=utf-8><body style='font-family:sans-serif;padding:24px;background:#f4f6fa;color:#1e293b'><h3>"
                        + escapeHtml(tr("web.title")) + "</h3><p>" + escapeHtml(tr("web.stub_desc", path))
                        + "</p><p><a href='/ui'>" + escapeHtml(tr("web.open_console")) + "</a></p></body>";
                    writeResponse(out, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), null, keepAlive);
                    if (!keepAlive) return;
                    continue;
                }

                addLog("OTHER 404 " + method + " " + path);
                writeResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8), null, keepAlive);
                if (!keepAlive) return;
            }
        } catch (Exception e) {
            Log.d(TAG, "Conn closed: " + e.getMessage());
        }
    }

    private JSONObject buildStatusJson() throws Exception {
        JSONObject h = new JSONObject();
        h.put("ok", true);
        h.put("variant", config.variant);
        h.put("app_version", config.appVersion);
        h.put("package_id", config.packageId);
        h.put("port", port);
        h.put("language", config.language);
        h.put("effective_language", i18n != null ? i18n.getEffectiveLang() : config.language);
        h.put("translator_collect_missing", config.translatorCollectMissing);
        h.put("hooks_active", NativeBridge.isHooked());
        h.put("asset_mode", config.assetMode);
        h.put("asset_status", assets.getStatusSummary());
        h.put("remote_auto_download", config.remoteAutoDownload);
        h.put("remote_mirrors", config.remoteMirrors);
        h.put("remote_hits", assets.getRemoteHitCount());
        h.put("remote_bytes", assets.getRemoteBytesDownloaded());
        h.put("installed_semantic_packs", assets.countInstalledSemanticPacks());
        h.put("total_semantic_packs", assets.getSemanticPacks().length);

        h.put("unlock_all", config.unlockAll);
        h.put("max_all_levels", config.maxAllLevels);
        h.put("gacha_all_banners", !"latest20".equalsIgnoreCase(config.gachaFilter));
        h.put("gacha_filter", config.gachaFilter);
        h.put("gacha_sort_order", config.gachaSortOrder);
        h.put("gacha_pin_series_id", config.gachaPinSeriesId);
        h.put("time_mode", config.timeMode);
        h.put("custom_date_time", config.customDateTime);
        h.put("effective_server_date", config.getEffectiveServerDateIso());
        h.put("missions_default_completed", config.missionsDefaultCompleted);
        h.put("hide_red_badges", config.hideRedBadges);

        h.put("header_show_chapter_rank", config.headerShowChapterRank);
        h.put("header_show_bgm_player", config.headerShowBgmPlayer);
        h.put("header_show_help", config.headerShowHelp);
        h.put("header_show_offline_badge", config.headerShowOfflineBadge);
        h.put("header_show_jewel", config.headerShowJewel);
        h.put("header_offline_badge_opens_console", config.headerOfflineBadgeOpensConsole);

        h.put("show_beginner_mission", config.showBeginnerMission);
        h.put("enable_login_bonus", config.enableLoginBonus);
        h.put("home_bgm_mode", config.homeBgmMode);
        h.put("show_movie_download_size", config.showMovieDownloadSize);
        h.put("disable_volume_auto_protect", config.disableVolumeAutoProtect);

        h.put("title_show_credits", config.titleShowCredits);
        h.put("title_show_copyright", config.titleShowCopyright);
        h.put("title_show_clear_cache", config.titleShowClearCache);
        h.put("title_show_important_notice", config.titleShowImportantNotice);
        h.put("title_show_refund_info", config.titleShowRefundInfo);
        h.put("title_show_legacy_online_buttons", config.titleShowLegacyOnlineButtons);

        h.put("player_name", store.getPlayerName());
        h.put("watched_adv", store.countSaveTable("adv_watched"));
        h.put("rhythm_scores", store.countSaveTable("rhythm_scores"));
        h.put("gacha_pulls", store.countSaveTable("gacha_history"));
        h.put("quest_clears", store.countSaveTable("quest_clears"));
        h.put("card_progress", store.countSaveTable("card_progress"));
        h.put("shop_purchases", store.countSaveTable("shop_purchases"));
        h.put("missions_claimed", store.countSaveTable("missions_claimed"));
        return h;
    }

    private static boolean parseBool(String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v);
    }

    private Map<String, String> parseForm(String formBody) {
        Map<String, String> m = new HashMap<>();
        if (formBody == null || formBody.isEmpty()) return m;
        for (String pair : formBody.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim();
                m.put(k, v);
            } catch (Exception ignored) {}
        }
        return m;
    }

    private void handleUpdateProfile(String formBody) {
        Map<String, String> f = parseForm(formBody);
        if (f.containsKey("playerName") && !f.get("playerName").isEmpty()) {
            store.setKv("player_name", f.get("playerName"));
        }
        if (f.containsKey("comment")) {
            store.setKv("comment", f.get("comment"));
        }
        addLog("Updated player profile");
    }

    private void handleUpdateConfig(String formBody) {
        Map<String, String> f = parseForm(formBody);
        String section = f.get("form_section");

        if (f.containsKey("assetMode")) config.assetMode = f.get("assetMode");
        if (f.containsKey("lanUrl")) config.lanUrl = f.get("lanUrl");
        if (f.containsKey("llpackDir")) config.llpackDir = f.get("llpackDir");
        if (f.containsKey("rawDir")) config.rawDir = f.get("rawDir");
        if (f.containsKey("remoteMirrors")) config.remoteMirrors = f.get("remoteMirrors");
        if (f.containsKey("downloadConcurrency")) {
            try {
                config.downloadConcurrency = Math.max(4, Math.min(64, Integer.parseInt(f.get("downloadConcurrency"))));
            } catch (Exception ignored) {}
        }
        if (f.containsKey("homeBgmMode")) config.homeBgmMode = f.get("homeBgmMode");
        if (f.containsKey("timeMode")) {
            config.timeMode = f.get("timeMode");
            config.resetCustomTimeAnchor();
        }
        if (f.containsKey("customDateTime") && !f.get("customDateTime").isEmpty()) {
            config.customDateTime = f.get("customDateTime");
            config.resetCustomTimeAnchor();
        }
        if (f.containsKey("gachaFilter")) {
            config.gachaFilter = f.get("gachaFilter");
            config.gachaAllBanners = !"latest20".equalsIgnoreCase(config.gachaFilter);
        }
        if (f.containsKey("gachaSortOrder")) config.gachaSortOrder = f.get("gachaSortOrder");
        if (f.containsKey("gachaPinSeriesId")) {
            try { config.gachaPinSeriesId = Integer.parseInt(f.get("gachaPinSeriesId")); } catch (Exception ignored) { config.gachaPinSeriesId = 0; }
        }

        boolean prevUnlock = config.unlockAll;
        boolean prevMaxLvl = config.maxAllLevels;
        String prevLang = config.language;
        boolean prevCollect = config.translatorCollectMissing;
        if (f.containsKey("language")) config.language = f.get("language");
        if ("v65_all".equals(section)) {
            config.translatorCollectMissing = f.containsKey("translatorCollectMissing");
            // Checkbox form submission: present => true, omitted => false
            config.headerShowChapterRank = f.containsKey("headerShowChapterRank");
            config.headerShowBgmPlayer = f.containsKey("headerShowBgmPlayer");
            config.headerShowHelp = f.containsKey("headerShowHelp");
            config.headerShowOfflineBadge = f.containsKey("headerShowOfflineBadge");
            config.headerShowJewel = f.containsKey("headerShowJewel");
            config.headerOfflineBadgeOpensConsole = f.containsKey("headerOfflineBadgeOpensConsole");

            config.showBeginnerMission = f.containsKey("showBeginnerMission");
            config.enableLoginBonus = f.containsKey("enableLoginBonus");
            config.showMovieDownloadSize = f.containsKey("showMovieDownloadSize");
            config.disableVolumeAutoProtect = f.containsKey("disableVolumeAutoProtect");
            config.missionsDefaultCompleted = f.containsKey("missionsDefaultCompleted");
            config.hideRedBadges = f.containsKey("hideRedBadges");
            config.maxAllLevels = f.containsKey("maxAllLevels");

            config.titleShowCredits = f.containsKey("titleShowCredits");
            config.titleShowCopyright = f.containsKey("titleShowCopyright");
            config.titleShowClearCache = f.containsKey("titleShowClearCache");
            config.titleShowImportantNotice = f.containsKey("titleShowImportantNotice");
            config.titleShowRefundInfo = f.containsKey("titleShowRefundInfo");
            config.titleShowLegacyOnlineButtons = f.containsKey("titleShowLegacyOnlineButtons");
            config.remoteAutoDownload = f.containsKey("remoteAutoDownload");
            config.autoPromotePacks = f.containsKey("autoPromotePacks");

            if (f.containsKey("unlockAll")) config.unlockAll = parseBool(f.get("unlockAll"));
            if (f.containsKey("gachaAllBanners") && !f.containsKey("gachaFilter")) {
                config.gachaAllBanners = parseBool(f.get("gachaAllBanners"));
                config.gachaFilter = config.gachaAllBanners ? "all" : "latest20";
            }
        } else {
            // Partial API POST updates (e.g. curl test scripts)
            if (f.containsKey("unlockAll")) config.unlockAll = parseBool(f.get("unlockAll"));
            if (f.containsKey("maxAllLevels")) config.maxAllLevels = parseBool(f.get("maxAllLevels"));
            if (f.containsKey("gachaAllBanners") && !f.containsKey("gachaFilter")) {
                config.gachaAllBanners = parseBool(f.get("gachaAllBanners"));
                config.gachaFilter = config.gachaAllBanners ? "all" : "latest20";
            }
            if (f.containsKey("missionsDefaultCompleted")) config.missionsDefaultCompleted = parseBool(f.get("missionsDefaultCompleted"));
            if (f.containsKey("hideRedBadges")) config.hideRedBadges = parseBool(f.get("hideRedBadges"));
            if (f.containsKey("headerShowChapterRank")) config.headerShowChapterRank = parseBool(f.get("headerShowChapterRank"));
            if (f.containsKey("headerShowBgmPlayer")) config.headerShowBgmPlayer = parseBool(f.get("headerShowBgmPlayer"));
            if (f.containsKey("headerShowHelp")) config.headerShowHelp = parseBool(f.get("headerShowHelp"));
            if (f.containsKey("headerShowOfflineBadge")) config.headerShowOfflineBadge = parseBool(f.get("headerShowOfflineBadge"));
            if (f.containsKey("headerShowJewel")) config.headerShowJewel = parseBool(f.get("headerShowJewel"));
            if (f.containsKey("headerOfflineBadgeOpensConsole")) config.headerOfflineBadgeOpensConsole = parseBool(f.get("headerOfflineBadgeOpensConsole"));
            if (f.containsKey("showBeginnerMission")) config.showBeginnerMission = parseBool(f.get("showBeginnerMission"));
            if (f.containsKey("enableLoginBonus")) config.enableLoginBonus = parseBool(f.get("enableLoginBonus"));
            if (f.containsKey("showMovieDownloadSize")) config.showMovieDownloadSize = parseBool(f.get("showMovieDownloadSize"));
            if (f.containsKey("disableVolumeAutoProtect")) config.disableVolumeAutoProtect = parseBool(f.get("disableVolumeAutoProtect"));
            if (f.containsKey("titleShowCredits")) config.titleShowCredits = parseBool(f.get("titleShowCredits"));
            if (f.containsKey("titleShowCopyright")) config.titleShowCopyright = parseBool(f.get("titleShowCopyright"));
            if (f.containsKey("titleShowClearCache")) config.titleShowClearCache = parseBool(f.get("titleShowClearCache"));
            if (f.containsKey("titleShowImportantNotice")) config.titleShowImportantNotice = parseBool(f.get("titleShowImportantNotice"));
            if (f.containsKey("titleShowRefundInfo")) config.titleShowRefundInfo = parseBool(f.get("titleShowRefundInfo"));
            if (f.containsKey("titleShowLegacyOnlineButtons")) config.titleShowLegacyOnlineButtons = parseBool(f.get("titleShowLegacyOnlineButtons"));
            if (f.containsKey("remoteAutoDownload")) config.remoteAutoDownload = parseBool(f.get("remoteAutoDownload"));
            if (f.containsKey("autoPromotePacks")) config.autoPromotePacks = parseBool(f.get("autoPromotePacks"));
            if (f.containsKey("translatorCollectMissing")) config.translatorCollectMissing = parseBool(f.get("translatorCollectMissing"));
        }

        if (config.unlockAll != prevUnlock || config.maxAllLevels != prevMaxLvl) {
            api.invalidateCardCache();
        }
        config.save();
        if (!prevLang.equals(config.language) || prevCollect != config.translatorCollectMissing) {
            if (i18n != null) i18n.syncToNative();
        }
        assets.clearRedirectCache();
        assets.reloadPackIndex();
        addLog("Saved v6.5 config & synced native hooks");
    }

    private static byte[] extractUploadedSqlite(byte[] body, String contentType) {
        if (body == null || body.length < 16) return new byte[0];
        if (body[0] == 'S' && body[1] == 'Q' && body[2] == 'L' && body[3] == 'i') {
            return body;
        }
        byte[] magic = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
        int start = indexOfBytes(body, magic, 0);
        if (start < 0) return new byte[0];
        int end = body.length;
        if (contentType != null && contentType.contains("boundary=")) {
            String bnd = contentType.substring(contentType.indexOf("boundary=") + 9).trim();
            int semi = bnd.indexOf(';');
            if (semi > 0) bnd = bnd.substring(0, semi).trim();
            if (bnd.startsWith("\"") && bnd.endsWith("\"") && bnd.length() > 2) bnd = bnd.substring(1, bnd.length() - 1);
            byte[] sep = ("\r\n--" + bnd).getBytes(StandardCharsets.US_ASCII);
            int pos = indexOfBytes(body, sep, start + 16);
            if (pos > start) end = pos;
        }
        byte[] out = new byte[end - start];
        System.arraycopy(body, start, out, 0, out.length);
        return out;
    }

    private static int indexOfBytes(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = from; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    public int clearHotCache() {
        int removed = 0;
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null) {
            File dDir = new File(ext, "D");
            removed += deleteFilesOnly(dDir);
            if (!dDir.exists()) dDir.mkdirs();
        }
        File intD = new File(ctx.getFilesDir(), "D");
        if (intD.isDirectory()) {
            removed += deleteFilesOnly(intD);
        }
        // Schedule clean catalog reset on next launch (before Unity opens SQLCipher) so F=1 entries re-populate cleanly
        try {
            File offlineDir = new File(ctx.getFilesDir(), "offline");
            if (!offlineDir.exists()) offlineDir.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(new File(offlineDir, ".reset_catalog"))) {
                fos.write('1');
            }
        } catch (Exception ignored) {}
        return removed;
    }

    private int deleteFilesOnly(File dir) {
        if (dir == null || !dir.isDirectory()) return 0;
        int count = 0;
        File[] list = dir.listFiles();
        if (list == null) return 0;
        for (File f : list) {
            if (f.isDirectory()) {
                count += deleteFilesOnly(f);
            } else if (f.delete()) {
                count++;
            }
        }
        return count;
    }

    private String renderLangBarHtml() {
        String cur = config.language == null ? "auto" : config.language;
        String[][] langs = {
            {"auto", tr("i18n.lang_auto")},
            {"ja", tr("i18n.lang_ja")},
            {"en", tr("i18n.lang_en")},
            {"zh-CN", tr("i18n.lang_zh_cn")},
            {"zh-TW", tr("i18n.lang_zh_tw")},
        };
        StringBuilder lb = new StringBuilder();
        lb.append("<div class=langbar>");
        for (String[] pair : langs) {
            boolean act = pair[0].equalsIgnoreCase(cur);
            lb.append("<button type=button class='langpill").append(act ? " active" : "")
              .append("' onclick=\"setLang('").append(pair[0]).append("')\">")
              .append(escapeHtml(pair[1])).append("</button>");
        }
        lb.append("</div>");
        return lb.toString();
    }

    private String renderI18nStatsLine() {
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

    private String renderUiHtml(Map<String, String> qp) {
        boolean savedBanner = "1".equals(qp.get("saved"));
        boolean langSaved = "1".equals(qp.get("langsaved"));
        boolean reloaded = "1".equals(qp.get("reloaded"));
        boolean welcomeMode = "1".equals(qp.get("welcome"));
        String importState = qp.getOrDefault("import", "");
        String exportedCnt = qp.get("exported");
        String exportPath = qp.getOrDefault("export_path", "");

        boolean hookOk = NativeBridge.isHooked();
        boolean packOk = assets.countInstalledSemanticPacks() > 0 || config.remoteAutoDownload || "lan".equalsIgnoreCase(config.assetMode);
        String effLang = i18n != null ? i18n.getEffectiveLang() : "en";
        String clientTJson = i18n != null ? i18n.getClientJsStrings().toString() : "{}";

        StringBuilder sb = new StringBuilder(16384);
        sb.append("<!doctype html><html><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>")
          .append("<title>").append(escapeHtml(tr("page.title"))).append("</title>")
          .append("<style>")
          .append("*{box-sizing:border-box}body{font-family:system-ui,-apple-system,sans-serif;background:#f6f8fc;color:#1a1c1e;max-width:720px;margin:0 auto;padding:16px 16px 40px}")
          .append(".banner{padding:10px 14px;border-radius:16px;margin-bottom:12px;font-weight:500;font-size:14px}")
          .append(".b-ok{background:#e6f4ea;color:#1e7e34}.b-err{background:#f9dedc;color:#b3261e}")
          .append(".card{background:#fff;border-radius:20px;padding:16px 18px;margin-bottom:12px}")
          .append(".card-welcome{background:#e9eef6}")
          .append(".langbar{display:flex;flex-wrap:wrap;gap:6px;margin-bottom:12px}")
          .append(".langpill{padding:6px 14px;border:1px solid #c5c6d0;border-radius:99px;background:#fff;color:#45474e;font-size:13px;font-weight:500;cursor:pointer}")
          .append(".langpill.active{background:#dce3f2;border-color:#dce3f2;color:#141c2b;font-weight:600}")
          .append("h3{margin:0 0 12px;font-size:16px;font-weight:600;color:#1a1c1e;display:flex;align-items:center;justify-content:space-between;gap:8px}")
          .append(".pill{display:inline-block;padding:4px 10px;border-radius:99px;font-size:12px;font-weight:600}")
          .append(".p-green{background:#e6f4ea;color:#1e7e34}.p-amber{background:#fef7e0;color:#a86400}.p-red{background:#f9dedc;color:#b3261e}.p-slate{background:#eef2f8;color:#45474e}.p-blue{background:#dce3f2;color:#141c2b}")
          .append(".meta{font-size:13px;color:#45474e;line-height:1.6}")
          .append(".grid{display:grid;grid-template-columns:repeat(4,1fr);gap:8px;margin-top:12px;padding-top:12px;border-top:1px solid #eceff5}")
          .append(".stat{text-align:center}.stat span{font-size:12px;color:#45474e}.stat b{display:block;font-size:18px;font-weight:600;color:#1a1c1e;margin-top:2px;font-variant-numeric:tabular-nums}")
          .append(".trow{display:flex;align-items:center;justify-content:space-between;padding:10px 0;border-bottom:1px solid #f0f2f7;gap:12px}")
          .append(".trow:last-child{border-bottom:0}.trow span{font-size:14px;font-weight:500;color:#1a1c1e}")
          .append(".sw{position:relative;display:inline-block;width:48px;height:28px;flex-shrink:0}")
          .append(".sw input{opacity:0;width:0;height:0}.sl{position:absolute;cursor:pointer;inset:0;background:#eef2f8;border:2px solid #75777f;border-radius:99px;transition:.16s}")
          .append(".sl:before{content:'';position:absolute;height:14px;width:14px;left:5px;top:5px;background:#75777f;border-radius:50%;transition:.16s}")
          .append(".sw input:checked+.sl{background:#355ca8;border-color:#355ca8}.sw input:checked+.sl:before{background:#fff;height:20px;width:20px;left:22px;top:2px}")
          .append("label.fl{display:block;font-size:12px;font-weight:600;color:#45474e;margin-top:12px}")
          .append("input[type=text],input[type=file],input[type=datetime-local],select,textarea{width:100%;padding:10px 12px;margin-top:4px;border:1px solid #c5c6d0;border-radius:12px;font-size:14px;background:#fff;color:#1a1c1e;font-family:inherit}")
          .append(".btnrow{display:flex;flex-wrap:wrap;gap:8px;margin-top:14px}")
          .append("button,.btn{display:inline-block;padding:10px 18px;border:0;border-radius:99px;background:#355ca8;color:#fff;font-weight:600;cursor:pointer;text-decoration:none;font-size:14px}")
          .append(".btn-sm{padding:6px 14px;font-size:12px;border-radius:99px}")
          .append(".btn-ok{background:#355ca8}.btn-warn{background:#e9eef6;color:#141c2b}.btn-danger{background:#f9dedc;color:#410e0b}.btn-ghost{background:#dce3f2;color:#141c2b}")
          .append(".pbar{width:100%;height:4px;background:#dce3f2;border-radius:99px;overflow:hidden;margin:10px 0}")
          .append(".pbar-in{height:100%;background:#355ca8;width:0;transition:width .25s linear}")
          .append(".pbar-sm{width:100%;height:4px;background:#dce3f2;border-radius:99px;overflow:hidden;margin-top:6px}")
          .append(".pbar-sm-in{height:100%;background:#355ca8;width:0;transition:width .25s linear}")
          .append(".actsub{margin-top:10px;padding-top:8px;border-top:1px solid #eceff5;font-size:12px;color:#45474e}")
          .append(".actitem{margin-top:6px}.actitem-top{display:flex;justify-content:space-between;gap:8px}")
          .append("details.pkgrp{background:#fff;border-radius:16px;margin-top:8px;overflow:hidden;border:1px solid #eceff5}")
          .append("details.pkgrp summary{padding:12px 14px;font-size:14px;font-weight:600;cursor:pointer;display:flex;justify-content:space-between;align-items:center;list-style:none}")
          .append(".pkrow{display:flex;align-items:center;justify-content:space-between;gap:8px;padding:10px 14px;border-top:1px solid #f0f2f7;font-size:13px}")
          .append(".pkinfo{min-width:0;flex:1}.pktitle{font-weight:500;color:#1a1c1e}.pksub{font-size:12px;color:#45474e;margin-top:2px}")
          .append("pre{background:#eef2f8;color:#1a1c1e;padding:12px;border-radius:12px;overflow:auto;max-height:240px;font-size:11px;margin:8px 0 0}")
          .append("</style></head><body>");

        if (savedBanner) sb.append("<div class='banner b-ok'>").append(escapeHtml(tr("banner.saved"))).append("</div>");
        if (langSaved) sb.append("<div class='banner b-ok'>").append(escapeHtml(tr("banner.lang_saved", i18n != null ? i18n.getLangDisplayName(effLang) : effLang))).append("</div>");
        if (reloaded) sb.append("<div class='banner b-ok'>").append(escapeHtml(tr("banner.i18n_reloaded", effLang, i18n != null ? i18n.getLastExternalOverrides() : 0))).append("</div>");
        if (exportedCnt != null) sb.append("<div class='banner b-ok'>").append(escapeHtml(tr("banner.i18n_exported", exportedCnt, exportPath))).append("</div>");
        if ("ok".equals(importState)) sb.append("<div class='banner b-ok'>").append(escapeHtml(tr("banner.import_ok"))).append("</div>");
        if ("fail".equals(importState)) sb.append("<div class='banner b-err'>").append(escapeHtml(tr("banner.import_fail"))).append("</div>");

        sb.append(renderLangBarHtml());

        if (welcomeMode) {
            sb.append("<div class='card card-welcome' id=welcomeCard><h3><span>")
              .append(escapeHtml(tr("welcome.title", config.appVersion)))
              .append("</span><span class='pill p-blue'>").append(escapeHtml(tr("welcome.badge"))).append("</span></h3>")
              .append("<div class=meta>").append(tr("welcome.body")).append("</div>")
              .append("<div class=btnrow>")
              .append("<button type=button class='btn-ok' id=wBtnCore onclick=\"startWelcomeDl('core_rec')\">").append(escapeHtml(tr("welcome.btn_core_static"))).append("</button>")
              .append("<button type=button id=wBtnAll onclick=\"startWelcomeDl('all')\">").append(escapeHtml(tr("welcome.btn_all_static"))).append("</button>")
              .append("<button type=button class='btn-ghost' onclick='closeConsole()'>").append(escapeHtml(tr("welcome.btn_skip"))).append("</button>")
              .append("</div></div>");
        }

        // 1. System Status Card
        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.system", config.appVersion)))
          .append("</span><span class='pill ").append(hookOk ? "p-green" : "p-red").append("'>")
          .append(escapeHtml(hookOk ? tr("pill.hook_ready") : tr("pill.hook_off"))).append("</span></h3>")
          .append("<div class=meta>").append(tr("status.line_pkg_port", escapeHtml(config.packageId), port))
          .append("<br>").append(escapeHtml(tr("status.line_assets"))).append("<span class='pill ").append(packOk ? "p-green" : "p-amber").append("'>")
          .append(escapeHtml(assets.getStatusSummary())).append("</span></div>")
          .append("<div class=grid>")
          .append("<div class=stat><span>").append(escapeHtml(tr("stat.adv"))).append("</span><b>").append(store.countSaveTable("adv_watched")).append("</b></div>")
          .append("<div class=stat><span>").append(escapeHtml(tr("stat.rhythm"))).append("</span><b>").append(store.countSaveTable("rhythm_scores")).append("</b></div>")
          .append("<div class=stat><span>").append(escapeHtml(tr("stat.gacha"))).append("</span><b>").append(store.countSaveTable("gacha_history")).append("</b></div>")
          .append("<div class=stat><span>").append(escapeHtml(tr("stat.quest"))).append("</span><b>").append(store.countSaveTable("quest_clears")).append("</b></div>")
          .append("</div></div>");

        // 1b. Semantic Pack Manager Card
        sb.append("<div class=card id=packMgrCard><h3><span>").append(escapeHtml(tr("card.packs")))
          .append("</span><span class='pill p-slate' id=pmBadge>...</span></h3>")
          .append("<div class=meta id=pmSummary>").append(escapeHtml(tr("pack.summary_default"))).append("</div>")
          .append("<div id=pmActive style='display:none;margin-top:10px;padding:12px;background:#f8fafc;border:1px solid #cbd5e1;border-radius:10px'>")
          .append("<div style='display:flex;justify-content:space-between;align-items:baseline;font-size:13px;font-weight:700'><span id=pmActTitle></span><span id=pmActPct style='color:#1d4ed8;font-size:15px'></span></div>")
          .append("<div class=pbar><div class=pbar-in id=pmActBar></div></div>")
          .append("<div id=pmActMeta style='font-size:12px;color:#334155;line-height:1.6'></div>")
          .append("<div id=pmActList class=actsub style='display:none'></div>")
          .append("<div class=btnrow style='margin-top:10px'>")
          .append("<button type=button class='btn-sm btn-danger' onclick='cancelPackDl()'>").append(escapeHtml(tr("btn.cancel_dl"))).append("</button>")
          .append("<button type=button class='btn-sm btn-ghost' id=bgPlayBtn style='display:none' onclick='closeConsole()'>").append(escapeHtml(tr("btn.play_bg_dl"))).append("</button>")
          .append("</div></div>")
          .append("<div id=pmErr class='banner b-err' style='display:none;margin-top:10px;margin-bottom:0'></div>")
          .append("<div class=btnrow>")
          .append("<button type=button class='btn-sm btn-ok' id=btnCoreRec onclick=\"dlGroup('core_rec')\">").append(escapeHtml(tr("btn.dl_core_static"))).append("</button>")
          .append("<button type=button class='btn-sm' id=btnAllPacks onclick=\"dlGroup('all')\">").append(escapeHtml(tr("btn.dl_all_static"))).append("</button>")
          .append("<button type=button class='btn-sm btn-ghost' id=permBtn style='display:none' onclick='openPerm()'>").append(escapeHtml(tr("btn.grant_perm"))).append("</button>")
          .append("</div><div id=pmGroups></div></div>");

        // 2. Main Unified Switch Form
        sb.append("<form method=POST action='/_offline/config'><input type=hidden name=form_section value=v65_all>");

        // 2a. Language & Community Translation Preview Card
        String extDirShow = i18n != null ? i18n.getExternalLocaleDirDisplay(effLang) : "/sdcard/Download/LinkLikeOffline/locales/";
        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.i18n")))
          .append("</span><span class='pill p-green'>").append(escapeHtml(tr("badge.instant"))).append("</span></h3>")
          .append("<div class=meta>").append(escapeHtml(renderRenderStatsSafe()))
          .append("<br>").append(escapeHtml(tr("i18n.ext_dir"))).append(": <code>").append(escapeHtml(extDirShow)).append("</code></div>")
          .append("<label class=fl>").append(escapeHtml(tr("field.language"))).append("</label><select name=language>")
          .append(opt("auto", escapeHtml(tr("i18n.lang_auto")), config.language))
          .append(opt("ja", escapeHtml(tr("i18n.lang_ja")), config.language))
          .append(opt("en", escapeHtml(tr("i18n.lang_en")), config.language))
          .append(opt("zh-CN", escapeHtml(tr("i18n.lang_zh_cn")), config.language))
          .append(opt("zh-TW", escapeHtml(tr("i18n.lang_zh_tw")), config.language))
          .append("</select>")
          .append(toggleRow("translatorCollectMissing", escapeHtml(tr("field.i18n_collect")), config.translatorCollectMissing))
          .append("<div class=btnrow>")
          .append("<button type=button class='btn-sm btn-ok' onclick='reloadI18n()'>").append(escapeHtml(tr("btn.reload_i18n"))).append("</button>")
          .append("<button type=button class='btn-sm btn-ghost' onclick='exportMissing()'>").append(escapeHtml(tr("btn.export_missing"))).append("</button>")
          .append("</div></div>");

        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.header")))
          .append("</span><span class='pill p-green'>").append(escapeHtml(tr("badge.instant"))).append("</span></h3>")
          .append(toggleRow("headerShowChapterRank", escapeHtml(tr("field.hdr_chapter")), config.headerShowChapterRank))
          .append(toggleRow("headerShowBgmPlayer", escapeHtml(tr("field.hdr_bgm")), config.headerShowBgmPlayer))
          .append(toggleRow("headerShowHelp", escapeHtml(tr("field.hdr_help")), config.headerShowHelp))
          .append(toggleRow("headerShowOfflineBadge", escapeHtml(tr("field.hdr_offline")), config.headerShowOfflineBadge))
          .append(toggleRow("headerOfflineBadgeOpensConsole", escapeHtml(tr("field.hdr_offline_con")), config.headerOfflineBadgeOpensConsole))
          .append(toggleRow("headerShowJewel", escapeHtml(tr("field.hdr_jewel")), config.headerShowJewel))
          .append("</div>");

        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.clock")))
          .append("</span><span class='pill p-green'>").append(escapeHtml(tr("badge.instant"))).append("</span></h3>")
          .append("<label class=fl>").append(escapeHtml(tr("field.time_mode"))).append("</label><select name=timeMode id=timeMode onchange='toggleCustomTime()'>")
          .append(opt("fixed", escapeHtml(tr("opt.time_fixed")), config.timeMode))
          .append(opt("realtime", escapeHtml(tr("opt.time_realtime")), config.timeMode))
          .append(opt("custom", escapeHtml(tr("opt.time_custom")), config.timeMode))
          .append("</select>")
          .append("<div id=customTimeWrap style='").append("custom".equalsIgnoreCase(config.timeMode) ? "" : "display:none").append("'>")
          .append("<label class=fl>").append(escapeHtml(tr("field.custom_dt"))).append("</label><input type=datetime-local name=customDateTime value='")
          .append(escapeHtml(config.customDateTime)).append("'></div></div>");

        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.gacha")))
          .append("</span><span class='pill p-green'>").append(escapeHtml(tr("card.gacha_badge"))).append("</span></h3>")
          .append("<label class=fl>").append(escapeHtml(tr("field.gacha_filter"))).append("</label><select name=gachaFilter>")
          .append(opt("all", escapeHtml(tr("opt.gf_all")), config.gachaFilter))
          .append(opt("latest20", escapeHtml(tr("opt.gf_latest20")), config.gachaFilter))
          .append(opt("105", escapeHtml(tr("opt.gf_105")), config.gachaFilter))
          .append(opt("104", escapeHtml(tr("opt.gf_104")), config.gachaFilter))
          .append(opt("103", escapeHtml(tr("opt.gf_103")), config.gachaFilter))
          .append(opt("birthday", escapeHtml(tr("opt.gf_bday")), config.gachaFilter))
          .append(opt("special", escapeHtml(tr("opt.gf_special")), config.gachaFilter))
          .append("</select>")
          .append("<label class=fl>").append(escapeHtml(tr("field.gacha_sort"))).append("</label><select name=gachaSortOrder>")
          .append(opt("newest", escapeHtml(tr("opt.gs_newest")), config.gachaSortOrder))
          .append(opt("oldest", escapeHtml(tr("opt.gs_oldest")), config.gachaSortOrder))
          .append("</select>")
          .append("<label class=fl>").append(escapeHtml(tr("field.gacha_pin"))).append("</label>")
          .append("<input type=text id=gachaSearch placeholder='").append(escapeHtml(tr("field.gacha_search_ph"))).append("' oninput='filterGacha()'>")
          .append("<select name=gachaPinSeriesId id=gachaPinSelect>")
          .append("<option value='0'").append(config.gachaPinSeriesId == 0 ? " selected" : "").append(">").append(escapeHtml(tr("field.gacha_pin_none"))).append("</option>")
          .append(buildGachaPinOptionsHtml())
          .append("</select></div>");

        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.gameplay"))).append("</span></h3>")
          .append(toggleRow("showBeginnerMission", escapeHtml(tr("field.beginner_mission")), config.showBeginnerMission))
          .append(toggleRow("hideRedBadges", escapeHtml(tr("field.hide_badges")), config.hideRedBadges))
          .append(toggleRow("missionsDefaultCompleted", escapeHtml(tr("field.missions_done")), config.missionsDefaultCompleted))
          .append(toggleRow("maxAllLevels", escapeHtml(tr("field.max_levels")), config.maxAllLevels))
          .append(toggleRow("enableLoginBonus", escapeHtml(tr("field.login_bonus")), config.enableLoginBonus))
          .append(toggleRow("showMovieDownloadSize", escapeHtml(tr("field.movie_size")), config.showMovieDownloadSize))
          .append(toggleRow("disableVolumeAutoProtect", escapeHtml(tr("field.disable_vol_protect")), config.disableVolumeAutoProtect))
          .append("<label class=fl>").append(escapeHtml(tr("field.home_bgm"))).append("</label><select name=homeBgmMode>")
          .append(opt("v6", escapeHtml(tr("opt.bgm_v6")), config.homeBgmMode))
          .append(opt("v5", escapeHtml(tr("opt.bgm_v5")), config.homeBgmMode))
          .append("</select>")
          .append("<label class=fl>").append(escapeHtml(tr("field.unlock_mode"))).append("</label><select name=unlockAll>")
          .append(opt("1", escapeHtml(tr("opt.unlock_all")), config.unlockAll ? "1" : "0"))
          .append(opt("0", escapeHtml(tr("opt.unlock_prog")), config.unlockAll ? "1" : "0"))
          .append("</select></div>");

        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.title_menu"))).append("</span></h3>")
          .append(toggleRow("titleShowCredits", escapeHtml(tr("field.title_credits")), config.titleShowCredits))
          .append(toggleRow("titleShowCopyright", escapeHtml(tr("field.title_copyright")), config.titleShowCopyright))
          .append(toggleRow("titleShowClearCache", escapeHtml(tr("field.title_clear_cache")), config.titleShowClearCache))
          .append(toggleRow("titleShowImportantNotice", escapeHtml(tr("field.title_notice")), config.titleShowImportantNotice))
          .append(toggleRow("titleShowRefundInfo", escapeHtml(tr("field.title_refund")), config.titleShowRefundInfo))
          .append(toggleRow("titleShowLegacyOnlineButtons", escapeHtml(tr("field.title_legacy")), config.titleShowLegacyOnlineButtons))
          .append("</div>");

        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.assets"))).append("</span></h3>")
          .append(toggleRow("remoteAutoDownload", escapeHtml(tr("field.remote_auto")), config.remoteAutoDownload))
          .append(toggleRow("autoPromotePacks", escapeHtml(tr("field.auto_promote")), config.autoPromotePacks))
          .append("<label class=fl>").append(escapeHtml(tr("field.concurrency"))).append("</label><select name=downloadConcurrency>")
          .append(opt("8", escapeHtml(tr("opt.conc_8")), String.valueOf(config.downloadConcurrency)))
          .append(opt("16", escapeHtml(tr("opt.conc_16")), String.valueOf(config.downloadConcurrency)))
          .append(opt("24", escapeHtml(tr("opt.conc_24")), String.valueOf(config.downloadConcurrency)))
          .append(opt("32", escapeHtml(tr("opt.conc_32")), String.valueOf(config.downloadConcurrency)))
          .append(opt("48", escapeHtml(tr("opt.conc_48")), String.valueOf(config.downloadConcurrency)))
          .append("</select>")
          .append("<label class=fl>").append(escapeHtml(tr("field.mirrors"))).append("</label><textarea name=remoteMirrors rows=2>")
          .append(escapeHtml(config.remoteMirrors)).append("</textarea>")
          .append("<label class=fl>").append(escapeHtml(tr("field.asset_mode"))).append("</label><select name=assetMode>")
          .append(opt("auto", escapeHtml(tr("opt.asset_auto")), config.assetMode))
          .append(opt("remote", escapeHtml(tr("opt.asset_remote")), config.assetMode))
          .append(opt("llpack", escapeHtml(tr("opt.asset_llpack")), config.assetMode))
          .append(opt("lan", escapeHtml(tr("opt.asset_lan")), config.assetMode))
          .append(opt("dir", escapeHtml(tr("opt.asset_dir")), config.assetMode))
          .append("</select>")
          .append("<label class=fl>").append(escapeHtml(tr("field.llpack_dir"))).append("</label><input type=text name=llpackDir value='").append(escapeHtml(config.llpackDir)).append("'>")
          .append("<label class=fl>").append(escapeHtml(tr("field.lan_url"))).append("</label><input type=text name=lanUrl value='").append(escapeHtml(config.lanUrl)).append("' placeholder='http://192.168.1.10:18494'>")
          .append("<label class=fl>").append(escapeHtml(tr("field.raw_dir"))).append("</label><input type=text name=rawDir value='").append(escapeHtml(config.rawDir)).append("'>")
          .append("<div class=btnrow><button type=submit>").append(escapeHtml(tr("btn.save_all"))).append("</button></div></div></form>");

        // 3. Player Profile Card
        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.profile"))).append("</span></h3><form method=POST action='/_offline/profile'>")
          .append("<label class=fl>").append(escapeHtml(tr("field.player_name"))).append("</label><input type=text name=playerName value='").append(escapeHtml(store.getPlayerName())).append("'>")
          .append("<label class=fl>").append(escapeHtml(tr("field.comment"))).append("</label><input type=text name=comment value='").append(escapeHtml(store.getComment())).append("'>")
          .append("<div class=btnrow><button type=submit>").append(escapeHtml(tr("btn.update_profile"))).append("</button></div></form></div>");

        // 4. Backup & Maintenance Card
        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.backup"))).append("</span></h3>")
          .append("<div class=btnrow>")
          .append("<a class='btn btn-ok' href='/_offline/save_export'>").append(escapeHtml(tr("btn.export_save"))).append("</a>")
          .append("<form method=POST action='/_offline/clear_cache' style='margin:0'><button class='btn-danger' type=submit>").append(escapeHtml(tr("btn.clear_cache"))).append("</button></form>")
          .append("</div>")
          .append("<form method=POST action='/_offline/save_import' enctype='multipart/form-data'>")
          .append("<label class=fl>").append(escapeHtml(tr("field.import_file"))).append("</label><input type=file name=file accept='.db,.sqlite,*/*'>")
          .append("<div class=btnrow><button class='btn-warn' type=submit>").append(escapeHtml(tr("btn.import_save"))).append("</button></div></form></div>");

        // 5. Recent Logs Card
        sb.append("<div class=card><h3><span>").append(escapeHtml(tr("card.logs"))).append("</span></h3><pre>");
        synchronized (recentLogs) {
            for (String l : recentLogs) sb.append(escapeHtml(l)).append('\n');
        }
        sb.append("</pre></div>")
          .append("<script>")
          .append("var T=").append(clientTJson).append(";")
          .append("function tt(k){var s=T[k]||k;for(var i=1;i<arguments.length;i++){s=s.split('{'+(i-1)+'}').join(arguments[i]);}return s;}")
          .append("function setLang(l){fetch('/_offline/i18n_set?lang='+encodeURIComponent(l)+'&json=1',{method:'POST'}).then(function(){if(window.AndroidConsole&&AndroidConsole.refreshToolbar)AndroidConsole.refreshToolbar();window.location='/ui?langsaved=1';});}")
          .append("function reloadI18n(){fetch('/_offline/i18n_reload?json=1',{method:'POST'}).then(function(){if(window.AndroidConsole&&AndroidConsole.refreshToolbar)AndroidConsole.refreshToolbar();window.location='/ui?reloaded=1';});}")
          .append("function exportMissing(){fetch('/_offline/i18n_export_missing?json=1',{method:'POST'}).then(function(r){return r.json();}).then(function(d){window.location='/ui?exported='+encodeURIComponent(d.count||0)+'&export_path='+encodeURIComponent(d.path||'');});}")
          .append("function toggleCustomTime(){var s=document.getElementById('timeMode');var w=document.getElementById('customTimeWrap');if(s&&w)w.style.display=(s.value==='custom'?'block':'none');}")
          .append("var G_ALL=[];(function(){var sel=document.getElementById('gachaPinSelect');if(!sel)return;for(var i=1;i<sel.options.length;i++){G_ALL.push([sel.options[i].value,sel.options[i].text]);}})();")
          .append("function filterGacha(){var q=(document.getElementById('gachaSearch').value||'').trim().toLowerCase();var sel=document.getElementById('gachaPinSelect');if(!sel)return;var cur=sel.value;sel.options.length=1;var hits=0;for(var i=0;i<G_ALL.length;i++){if(q===''||G_ALL[i][1].toLowerCase().indexOf(q)>=0){var o=document.createElement('option');o.value=G_ALL[i][0];o.text=G_ALL[i][1];if(o.value===cur)o.selected=true;sel.add(o);hits++;}}if(q!==''&&hits===1)sel.selectedIndex=1;}")
          .append("function fmtSz(b){if(!b||b<0)b=0;if(b>=1073741824)return (b/1073741824).toFixed(2)+' GB';return (b/1048576).toFixed(1)+' MB';}")
          .append("function fmtEta(s){if(s==null||s<0)return '';if(s<60)return tt('pack.eta_sec',s);var m=Math.floor(s/60),r=s%60;return tt('pack.eta_min',m,(r<10?'0':'')+r);}")
          .append("function esc(s){return String(s||'').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');}")
          .append("function openPerm(){if(window.AndroidConsole)AndroidConsole.openAllFilesPermission();}")
          .append("function closeConsole(){if(window.AndroidConsole&&AndroidConsole.closeConsole)AndroidConsole.closeConsole();}")
          .append("var PM_OPEN={},PM_TIMER=null;")
          .append("function dlPack(id){fetch('/_offline/pack_download?id='+id,{method:'POST'}).then(function(){refreshPacks();});}")
          .append("function dlGroup(g){fetch('/_offline/pack_download?group='+encodeURIComponent(g),{method:'POST'}).then(function(){refreshPacks();});}")
          .append("function startWelcomeDl(g){var wc=document.getElementById('welcomeCard');if(wc)wc.style.display='none';dlGroup(g);var pm=document.getElementById('packMgrCard');if(pm)pm.scrollIntoView({behavior:'smooth'});}")
          .append("function cancelPackDl(){fetch('/_offline/pack_cancel',{method:'POST'}).then(function(){refreshPacks();});}")
          .append("function delPack(id){fetch('/_offline/pack_delete?id='+id,{method:'POST'}).then(function(){refreshPacks();});}")
          .append("function renderPacks(d){")
          .append("var b=document.getElementById('pmBadge'),s=document.getElementById('pmSummary'),act=document.getElementById('pmActive'),err=document.getElementById('pmErr'),gc=document.getElementById('pmGroups');")
          .append("if(!d||!d.packs||!d.packs.length){if(b)b.textContent=tt('pack.status.no_index');return;}")
          .append("var bc=document.getElementById('btnCoreRec'),ba=document.getElementById('btnAllPacks'),wc=document.getElementById('wBtnCore'),wa=document.getElementById('wBtnAll');")
          .append("if(bc&&d.core_rec_bytes>0)bc.textContent=tt('btn.dl_core_fmt',fmtSz(d.core_rec_bytes));")
          .append("if(ba&&d.total_bytes>0)ba.textContent=tt('btn.dl_all_fmt',fmtSz(d.total_bytes));")
          .append("if(wc&&d.core_rec_bytes>0)wc.textContent=tt('welcome.btn_core_fmt',fmtSz(d.core_rec_bytes));")
          .append("if(wa&&d.total_bytes>0)wa.textContent=tt('welcome.btn_all_fmt',fmtSz(d.total_bytes));")
          .append("b.textContent=tt('pack.status.offline_count',d.installed_count,d.total_count);")
          .append("b.className='pill '+(d.installed_count===d.total_count?'p-green':(d.is_busy?'p-amber':'p-slate'));")
          .append("var eff=d.effective_bytes!=null?d.effective_bytes:d.installed_bytes;")
          .append("s.textContent=tt('pack.summary_fmt',fmtSz(eff),fmtSz(d.total_bytes),d.installed_count,d.total_count)+(d.remote_hits>0?tt('pack.summary_remote_hits',d.remote_hits,fmtSz(d.remote_bytes)):'');")
          .append("if(d.last_error){err.style.display='block';err.textContent=tt('err.dl_prefix')+d.last_error;}else{err.style.display='none';}")
          .append("if(d.is_busy&&d.batch_total_bytes>0){")
          .append("act.style.display='block';")
          .append("var bpct=Math.min(100,Math.max(0,(d.batch_done_bytes*100)/d.batch_total_bytes));")
          .append("var stateTxt=d.active_state==='verifying'?tt('pack.state.verifying'):tt('pack.state.downloading');")
          .append("var wTxt=d.active_workers>0?tt('pack.workers_fmt',d.active_workers):'';")
          .append("document.getElementById('pmActTitle').textContent=stateTxt+' ('+d.batch_done_count+'/'+d.batch_total_count+wTxt+')';")
          .append("document.getElementById('pmActPct').textContent=bpct.toFixed(1)+'%';")
          .append("document.getElementById('pmActBar').style.width=bpct.toFixed(1)+'%';")
          .append("var spdM=d.speed_bps>0?(d.speed_bps/1048576):0;")
          .append("var spdTxt=spdM>0.05?(' · '+spdM.toFixed(1)+' MB/s ('+Math.round(d.speed_bps*8/1000000)+' Mbps)'):'';")
          .append("var etaTxt=fmtEta(d.batch_eta_sec);if(etaTxt)etaTxt=' · '+etaTxt;")
          .append("document.getElementById('pmActMeta').textContent=fmtSz(d.batch_done_bytes)+' / '+fmtSz(d.batch_total_bytes)+spdTxt+etaTxt;")
          .append("var al=document.getElementById('pmActList');")
          .append("if(d.active_packs&&d.active_packs.length){")
          .append("var ah='';for(var ai=0;ai<d.active_packs.length;ai++){var ap=d.active_packs[ai];var tag=ap.state==='verifying'?tt('pack.tag.verify'):tt('pack.tag.dl');ah+='<div class=actitem><div class=actitem-top><span>'+esc(tag+ap.title)+'</span><span>'+fmtSz(ap.done)+' / '+fmtSz(ap.total)+' ('+ap.pct.toFixed(1)+'%)</span></div><div class=pbar-sm><div class=pbar-sm-in style=\"width:'+ap.pct.toFixed(1)+'%;background:'+(ap.state==='verifying'?'#16a34a':'#2563eb')+'\"></div></div></div>';}")
          .append("al.innerHTML=ah;al.style.display='block';}else{al.style.display='none';}")
          .append("}else{act.style.display='none';}")
          .append("var order=['core','cards','audio','movie'],grps={};")
          .append("for(var i=0;i<d.packs.length;i++){var p=d.packs[i];if(!grps[p.group])grps[p.group]={label:p.group_label,items:[],sz:0,ins:0};grps[p.group].items.push(p);grps[p.group].sz+=p.size;if(p.status==='installed')grps[p.group].ins++;}")
          .append("var html='';for(var gi=0;gi<order.length;gi++){var gk=order[gi],g=grps[gk];if(!g)continue;")
          .append("html+='<details class=pkgrp'+(PM_OPEN[gk]?' open':'')+' ontoggle=\"PM_OPEN[\\''+gk+'\\']=this.open\"><summary><span>'+esc(g.label)+' ('+g.ins+'/'+g.items.length+' · '+fmtSz(g.sz)+')</span><button type=button class=\"btn-sm btn-ghost\" onclick=\"event.preventDefault();event.stopPropagation();dlGroup(\\''+gk+'\\')\">'+esc(tt('btn.dl_group'))+'</button></summary>';")
          .append("for(var j=0;j<g.items.length;j++){var p=g.items[j];var stBadge,actBtn,barHtml='';")
          .append("if(p.status==='installed'){stBadge='<span class=\"pill p-green\">'+esc(tt('pack.status.installed'))+'</span>';actBtn=p.deletable?'<button type=button class=\"btn-sm btn-ghost\" onclick=\"delPack('+p.id+')\">'+esc(tt('btn.remove'))+'</button>':'';}")
          .append("else if(p.status==='downloading'){stBadge='<span class=\"pill p-amber\">'+p.pct.toFixed(1)+'%</span>';actBtn='';barHtml='<div class=pbar-sm><div class=pbar-sm-in style=\"width:'+p.pct.toFixed(1)+'%\"></div></div>';}")
          .append("else if(p.status==='verifying'){stBadge='<span class=\"pill p-amber\">'+esc(tt('pack.status.verifying'))+'</span>';actBtn='';barHtml='<div class=pbar-sm><div class=pbar-sm-in style=\"width:100%;background:#16a34a\"></div></div>';}")
          .append("else if(p.status==='queued'){stBadge='<span class=\"pill p-amber\">'+esc(tt('pack.status.queued'))+'</span>';actBtn='';}")
          .append("else if(p.status==='partial'){stBadge='<span class=\"pill p-amber\">'+esc(tt('pack.status.partial',p.pct.toFixed(0)))+'</span>';actBtn='<button type=button class=\"btn-sm\" onclick=\"dlPack('+p.id+')\">'+esc(tt('btn.resume'))+'</button>';barHtml='<div class=pbar-sm><div class=pbar-sm-in style=\"width:'+p.pct.toFixed(1)+'%;background:#d97706\"></div></div>';}")
          .append("else{stBadge='<span class=\"pill p-slate\">'+esc(tt('pack.status.cloud'))+'</span>';actBtn='<button type=button class=\"btn-sm\" onclick=\"dlPack('+p.id+')\">'+esc(tt('btn.download'))+'</button>';}")
          .append("var subSz=(p.status==='downloading'||p.status==='partial')?(fmtSz(p.done_bytes)+' / '+fmtSz(p.size)):fmtSz(p.size);")
          .append("html+='<div class=pkrow><div class=pkinfo><div class=pktitle>'+esc(p.title)+'</div><div class=pksub>'+esc(p.filename)+' · '+subSz+' · '+esc(tt('pack.sub_files',p.file_count))+(p.error?' · <b style=color:#b91c1c>'+esc(p.error)+'</b>':'')+'</div>'+barHtml+'</div>'+stBadge+actBtn+'</div>';}")
          .append("html+='</details>';}gc.innerHTML=html;")
          .append("if(PM_TIMER){clearTimeout(PM_TIMER);PM_TIMER=null;}if(d.is_busy){PM_TIMER=setTimeout(refreshPacks,650);}}")
          .append("function refreshPacks(){fetch('/_offline/packs_status').then(function(r){return r.json();}).then(renderPacks).catch(function(){});}")
          .append("(function(){if(window.AndroidConsole){if(!AndroidConsole.hasAllFilesAccess()){var pb=document.getElementById('permBtn');if(pb)pb.style.display='inline-block';}var bg=document.getElementById('bgPlayBtn');if(bg)bg.style.display='inline-block';}refreshPacks();})();")
          .append("</script></body></html>");
        return sb.toString();
    }

    private String renderRenderStatsSafe() {
        return renderI18nStatsLine();
    }

    private String buildGachaPinOptionsHtml() {
        StringBuilder sb = new StringBuilder(16384);
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return "";
        try (Cursor c = mdb.rawQuery("SELECT Id, OrderId, StartTime, GachaSeriesName FROM GachaSeries ORDER BY OrderId ASC, Id DESC", null)) {
            while (c.moveToNext()) {
                int id = c.getInt(0);
                int ord = c.getInt(1);
                String iso = M1ApiHandler.ticksToIso(c.getLong(2));
                String ym = iso.length() >= 7 ? iso.substring(0, 7).replace('-', '/') : "";
                String name = M1ApiHandler.nonNull(c.getString(3)).replace('\u00A0', ' ');
                sb.append("<option value='").append(id).append("'")
                  .append(id == config.gachaPinSeriesId ? " selected" : "")
                  .append(">#").append(String.format(Locale.US, "%03d", ord))
                  .append(" [").append(ym).append("] ").append(escapeHtml(name))
                  .append("</option>");
            }
        } catch (Exception ignored) {}
        return sb.toString();
    }

    private static String toggleRow(String name, String label, boolean checked) {
        return "<div class=trow><span>" + label + "</span><label class=sw><input type=checkbox name='" + name + "' value=1"
            + (checked ? " checked" : "") + "><span class=sl></span></label></div>";
    }

    private static String opt(String val, String label, String cur) {
        return "<option value='" + val + "'" + (val.equals(cur) ? " selected" : "") + ">" + label + "</option>";
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;");
    }

    private static Map<String, String> mapOf(String k, String v) {
        Map<String, String> m = new HashMap<>();
        m.put(k, v);
        return m;
    }

    private static void writeResponse(OutputStream out, int code, String contentType, byte[] body, Map<String, String> extraHeaders, boolean keepAlive) throws IOException {
        String reason = code == 200 ? "OK" : (code == 302 ? "Found" : "Not Found");
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append(keepAlive ? "Connection: keep-alive\r\n\r\n" : "Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.US_ASCII);
    }
}
