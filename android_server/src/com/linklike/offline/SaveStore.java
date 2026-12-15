package com.linklike.offline;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Manages read-only masterdata_ro.sqlite and read-write player_save.db.
 * Zero PII by design; all unlockable cards/stories/stickers/musics derive cleanly from masterdata.
 */
public final class SaveStore {
    private static final String TAG = "LinkLikeOffline";

    private final File masterDbFile;
    private final File saveDbFile;
    private SQLiteDatabase masterDb;
    private SQLiteDatabase saveDb;

    public SaveStore(Context ctx, File masterDbFile) {
        this.masterDbFile = masterDbFile;
        File dir = new File(ctx.getFilesDir(), "offline");
        if (!dir.exists()) dir.mkdirs();
        this.saveDbFile = new File(dir, "player_save.db");
        open();
    }

    private synchronized void open() {
        if (masterDbFile.isFile()) {
            masterDb = SQLiteDatabase.openDatabase(masterDbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        }
        saveDb = SQLiteDatabase.openOrCreateDatabase(saveDbFile, null);
        initSaveSchema();
    }

    public SQLiteDatabase master() {
        return masterDb;
    }

    public SQLiteDatabase save() {
        return saveDb;
    }

    public File getSaveDbFile() {
        return saveDbFile;
    }

    private void initSaveSchema() {
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS adv_watched (adv_data_id INTEGER PRIMARY KEY, watched_at TEXT)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS card_display (card_series_id INTEGER PRIMARY KEY, display_card_id INTEGER NOT NULL)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS music_play (music_id INTEGER PRIMARY KEY, play_count INTEGER NOT NULL DEFAULT 0, latest_play_time TEXT)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS my_designs (id TEXT PRIMARY KEY, design_type INTEGER NOT NULL, name TEXT NOT NULL, parts_info TEXT NOT NULL, is_setting INTEGER NOT NULL DEFAULT 0)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS wallpapers (id TEXT PRIMARY KEY, info TEXT NOT NULL)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS rhythm_scores (music_id INTEGER NOT NULL, difficulty INTEGER NOT NULL, high_score INTEGER NOT NULL DEFAULT 0, technical_score REAL NOT NULL DEFAULT 0, max_combo INTEGER NOT NULL DEFAULT 0, clear_rank INTEGER NOT NULL DEFAULT 0, full_combo INTEGER NOT NULL DEFAULT 0, all_perfect INTEGER NOT NULL DEFAULT 0, play_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (music_id, difficulty))");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS decks (deck_kind TEXT NOT NULL, deck_index INTEGER NOT NULL, name TEXT NOT NULL, data_json TEXT NOT NULL, PRIMARY KEY (deck_kind, deck_index))");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS gacha_history (id INTEGER PRIMARY KEY AUTOINCREMENT, gacha_series_id INTEGER NOT NULL, card_datas_id INTEGER NOT NULL, created_at TEXT NOT NULL)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS quest_clears (stage_type TEXT NOT NULL, stage_id INTEGER NOT NULL, high_score INTEGER NOT NULL DEFAULT 0, stars INTEGER NOT NULL DEFAULT 3, PRIMARY KEY (stage_type, stage_id))");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS missions_claimed (mission_key TEXT PRIMARY KEY, claimed_at TEXT)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS card_progress (card_series_id INTEGER PRIMARY KEY, evolve_times INTEGER NOT NULL DEFAULT 0, style_level INTEGER NOT NULL DEFAULT 1, limit_break_times INTEGER NOT NULL DEFAULT 0, sp_skill_level INTEGER NOT NULL DEFAULT 1, skill_level INTEGER NOT NULL DEFAULT 1, rg_skill1_level INTEGER NOT NULL DEFAULT 1, rg_skill2_level INTEGER NOT NULL DEFAULT 1)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS shop_purchases (shop_key TEXT PRIMARY KEY, count INTEGER NOT NULL DEFAULT 0)");
        saveDb.execSQL("CREATE TABLE IF NOT EXISTS present_box (id INTEGER PRIMARY KEY AUTOINCREMENT, item_type INTEGER NOT NULL, item_id INTEGER NOT NULL, num INTEGER NOT NULL, name TEXT NOT NULL, comment TEXT NOT NULL, received INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL, received_at TEXT)");

        setKvIfAbsent("player_id", "100000001");
        setKvIfAbsent("player_name", "蓮ノ空ファン");
        setKvIfAbsent("comment", "よろしくお願いします！");
        setKvIfAbsent("birthday", "2000-01-01T00:00:00Z");
        setKvIfAbsent("fan_level", "100");
        setKvIfAbsent("jewel_free", "999999");
        setKvIfAbsent("jewel_paid", "999999");
        setKvIfAbsent("profile_icon_parts_info", "\"\"");
        setKvIfAbsent("profile_card_parts_info", "\"\"");
        setKvIfAbsent("current_wallpaper_id", "offline-wp-01");

        // Ensure 10 default design slots for card (type=1) and icon (type=2)
        try (Cursor c = saveDb.rawQuery("SELECT COUNT(*) FROM my_designs", null)) {
            if (c.moveToFirst() && c.getInt(0) == 0) {
                for (int t = 1; t <= 2; t++) {
                    for (int i = 1; i <= 10; i++) {
                        String id = String.format("00000000-0000-4000-8%03d-%012d", t, i);
                        saveDb.execSQL(
                            "INSERT OR IGNORE INTO my_designs(id, design_type, name, parts_info, is_setting) VALUES(?,?,?,?,?)",
                            new Object[]{id, t, "カスタム" + i, "{}", i == 1 ? 1 : 0}
                        );
                    }
                }
            }
        }
        // Seed one welcome gift already received (received=1) so PresentBox history is populated with zero unclaimed badge
        try (Cursor c = saveDb.rawQuery("SELECT COUNT(*) FROM present_box", null)) {
            if (c.moveToFirst() && c.getInt(0) == 0) {
                saveDb.execSQL(
                    "INSERT INTO present_box(item_type, item_id, num, name, comment, received, created_at, received_at) VALUES(3, 1002001, 3000, 'SIsCa', 'オフライン版開始記念プレゼント', 1, ?, ?)",
                    new Object[]{ConfigStore.SERVER_DATE_ISO, ConfigStore.SERVER_DATE_ISO}
                );
            }
        }
    }

    public synchronized String getKv(String k, String def) {
        try (Cursor c = saveDb.rawQuery("SELECT v FROM kv WHERE k=?", new String[]{k})) {
            if (c.moveToFirst()) return c.getString(0);
        } catch (Exception e) {
            Log.w(TAG, "getKv err: " + e);
        }
        return def;
    }

    public synchronized void setKv(String k, String v) {
        saveDb.execSQL("INSERT OR REPLACE INTO kv(k, v) VALUES(?, ?)", new Object[]{k, v});
    }

    public synchronized void setKvIfAbsent(String k, String v) {
        saveDb.execSQL("INSERT OR IGNORE INTO kv(k, v) VALUES(?, ?)", new Object[]{k, v});
    }

    public static final int MAX_MEMBER_FAN_LEVEL = 999;          // MemberFanLevels max (Id=1999)
    public static final long MAX_MEMBER_FAN_EXP = 2653050L;      // MemberFanLevels CumulativeExperience @ Lv.999
    public static final int MAX_PLAYER_FAN_LEVEL = 9999;         // 4-digit Profile UI cap (5 digits clip into (i) icon)
    public static final int MAX_MUSIC_MASTERY_LEVEL = 50;        // MusicLevels / MusicMasteryLevels max
    public static final int MAX_STAGE_GRADE_NUM = 1270;          // GradeDatas max (LOVELIVE Tier 1000)

    public String getPlayerId() { return getKv("player_id", "100000001"); }
    public String getPlayerName() { return getKv("player_name", "蓮ノ空ファン"); }
    public String getComment() { return getKv("comment", "よろしくお願いします！"); }
    public String getBirthday() { return getKv("birthday", "2000-01-01T00:00:00Z"); }
    public int getFanLevel() { return Integer.parseInt(getKv("fan_level", "100")); }
    public int getEffectiveFanLevel(ConfigStore cfg) {
        if (cfg != null && cfg.maxAllLevels) return MAX_PLAYER_FAN_LEVEL;
        return getFanLevel();
    }
    public int getEffectiveMemberFanLevel(ConfigStore cfg) {
        return (cfg != null && cfg.maxAllLevels) ? MAX_MEMBER_FAN_LEVEL : 100;
    }
    public long getEffectiveMemberFanExp(ConfigStore cfg) {
        return (cfg != null && cfg.maxAllLevels) ? MAX_MEMBER_FAN_EXP : 100000L;
    }
    public int getEffectiveMusicMasteryLevel(ConfigStore cfg) {
        return (cfg != null && cfg.maxAllLevels) ? MAX_MUSIC_MASTERY_LEVEL : 30;
    }
    public int getJewelFree() { return Integer.parseInt(getKv("jewel_free", "999999")); }
    public int getJewelPaid() { return Integer.parseInt(getKv("jewel_paid", "999999")); }

    public synchronized Set<Integer> getWatchedAdvIds() {
        Set<Integer> out = new HashSet<>();
        try (Cursor c = saveDb.rawQuery("SELECT adv_data_id FROM adv_watched", null)) {
            while (c.moveToNext()) out.add(c.getInt(0));
        }
        return out;
    }

    public synchronized void markAdvWatched(int advDataId) {
        saveDb.execSQL("INSERT OR REPLACE INTO adv_watched(adv_data_id, watched_at) VALUES(?, ?)",
            new Object[]{advDataId, ConfigStore.SERVER_DATE_ISO});
    }

    public synchronized Map<Integer, Integer> getCardDisplayOverrides() {
        Map<Integer, Integer> out = new HashMap<>();
        try (Cursor c = saveDb.rawQuery("SELECT card_series_id, display_card_id FROM card_display", null)) {
            while (c.moveToNext()) out.put(c.getInt(0), c.getInt(1));
        }
        return out;
    }

    public synchronized void setCardDisplayOverride(int seriesId, int displayCardId) {
        saveDb.execSQL("INSERT OR REPLACE INTO card_display(card_series_id, display_card_id) VALUES(?, ?)",
            new Object[]{seriesId, displayCardId});
    }

    public synchronized Map<Integer, int[]> getMusicPlayCounts() {
        // returns map musicId -> [play_count]
        Map<Integer, int[]> out = new HashMap<>();
        try (Cursor c = saveDb.rawQuery("SELECT music_id, play_count FROM music_play", null)) {
            while (c.moveToNext()) out.put(c.getInt(0), new int[]{c.getInt(1)});
        }
        return out;
    }

    public synchronized void incrementMusicPlay(int musicId) {
        saveDb.execSQL(
            "INSERT INTO music_play(music_id, play_count, latest_play_time) VALUES(?, 1, ?) " +
            "ON CONFLICT(music_id) DO UPDATE SET play_count = play_count + 1, latest_play_time = excluded.latest_play_time",
            new Object[]{musicId, ConfigStore.SERVER_DATE_ISO}
        );
    }

    public synchronized JSONArray getMyDesignsJson(int designType) {
        JSONArray arr = new JSONArray();
        try (Cursor c = saveDb.rawQuery(
            "SELECT id, design_type, name, parts_info, is_setting FROM my_designs WHERE design_type=? ORDER BY id",
            new String[]{String.valueOf(designType)})) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("d_profile_my_designs_id", c.getString(0));
                o.put("my_design_type", c.getInt(1));
                o.put("my_design_name", c.getString(2));
                o.put("my_design_parts_info", c.getString(3));
                o.put("is_setting", c.getInt(4) != 0);
                arr.put(o);
            }
        } catch (Exception e) {
            Log.w(TAG, "getMyDesignsJson err: " + e);
        }
        return arr;
    }

    public synchronized void saveMyDesign(String id, int designType, String name, String partsInfo, boolean isSetting) {
        if (isSetting) {
            saveDb.execSQL("UPDATE my_designs SET is_setting=0 WHERE design_type=?", new Object[]{designType});
        }
        saveDb.execSQL(
            "INSERT OR REPLACE INTO my_designs(id, design_type, name, parts_info, is_setting) VALUES(?,?,?,?,?)",
            new Object[]{id, designType, name, partsInfo, isSetting ? 1 : 0}
        );
    }

    public synchronized void deleteMyDesign(String id) {
        saveDb.execSQL("DELETE FROM my_designs WHERE id=?", new Object[]{id});
    }

    public synchronized JSONArray getWallpapersJson() {
        JSONArray arr = new JSONArray();
        try (Cursor c = saveDb.rawQuery("SELECT id, info FROM wallpapers ORDER BY id", null)) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("d_home_wall_paper_settings_id", c.getString(0));
                o.put("wallpaper_setting_info", c.getString(1));
                arr.put(o);
            }
        } catch (Exception ignored) {}
        return arr;
    }

    public synchronized void saveWallpaper(String id, String info) {
        saveDb.execSQL("INSERT OR REPLACE INTO wallpapers(id, info) VALUES(?, ?)", new Object[]{id, info});
    }

    // --- Progression mode per-card state ---
    // int[] layout: [0]=evolve_times, [1]=style_level, [2]=limit_break_times,
    //               [3]=sp_skill_level, [4]=skill_level, [5]=rg_skill1_level, [6]=rg_skill2_level
    public synchronized Map<Integer, int[]> getCardProgressMap() {
        Map<Integer, int[]> out = new HashMap<>();
        try (Cursor c = saveDb.rawQuery(
            "SELECT card_series_id, evolve_times, style_level, limit_break_times, sp_skill_level, skill_level, rg_skill1_level, rg_skill2_level FROM card_progress", null)) {
            while (c.moveToNext()) {
                out.put(c.getInt(0), new int[]{
                    c.getInt(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getInt(5), c.getInt(6), c.getInt(7)
                });
            }
        } catch (Exception ignored) {}
        return out;
    }

    public synchronized int[] getCardProgress(int seriesId, int minEvo) {
        try (Cursor c = saveDb.rawQuery(
            "SELECT evolve_times, style_level, limit_break_times, sp_skill_level, skill_level, rg_skill1_level, rg_skill2_level FROM card_progress WHERE card_series_id=?",
            new String[]{String.valueOf(seriesId)})) {
            if (c.moveToFirst()) {
                return new int[]{
                    Math.max(minEvo, c.getInt(0)), Math.max(1, c.getInt(1)), c.getInt(2),
                    Math.max(1, c.getInt(3)), Math.max(1, c.getInt(4)),
                    Math.max(1, c.getInt(5)), Math.max(1, c.getInt(6))
                };
            }
        } catch (Exception ignored) {}
        return new int[]{minEvo, 1, 0, 1, 1, 1, 1};
    }

    public synchronized void saveCardProgress(int seriesId, int[] p) {
        saveDb.execSQL(
            "INSERT OR REPLACE INTO card_progress(card_series_id, evolve_times, style_level, limit_break_times, sp_skill_level, skill_level, rg_skill1_level, rg_skill2_level) VALUES(?,?,?,?,?,?,?,?)",
            new Object[]{seriesId, p[0], p[1], p[2], p[3], p[4], p[5], p[6]}
        );
    }

    // --- Missions claimed ---
    public synchronized Set<String> getClaimedMissions() {
        Set<String> out = new HashSet<>();
        try (Cursor c = saveDb.rawQuery("SELECT mission_key FROM missions_claimed", null)) {
            while (c.moveToNext()) out.add(c.getString(0));
        } catch (Exception ignored) {}
        return out;
    }

    public synchronized void markMissionClaimed(String key) {
        saveDb.execSQL("INSERT OR REPLACE INTO missions_claimed(mission_key, claimed_at) VALUES(?, ?)",
            new Object[]{key, ConfigStore.SERVER_DATE_ISO});
    }

    // --- Shop purchases ---
    public synchronized long getShopPurchaseCount(String key) {
        try (Cursor c = saveDb.rawQuery("SELECT count FROM shop_purchases WHERE shop_key=?", new String[]{key})) {
            if (c.moveToFirst()) return c.getLong(0);
        } catch (Exception ignored) {}
        return 0L;
    }

    public synchronized long addShopPurchase(String key, long delta) {
        long next = getShopPurchaseCount(key) + Math.max(1L, delta);
        saveDb.execSQL("INSERT OR REPLACE INTO shop_purchases(shop_key, count) VALUES(?, ?)", new Object[]{key, next});
        return next;
    }

    // --- Present box ---
    public synchronized JSONArray getPresentItems(boolean received) {
        JSONArray arr = new JSONArray();
        try (Cursor c = saveDb.rawQuery(
            "SELECT id, item_type, item_id, num, name, comment, created_at, received_at FROM present_box WHERE received=? ORDER BY id DESC LIMIT 100",
            new String[]{received ? "1" : "0"})) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("d_present_boxes_id", String.format("00000000-0000-4000-b000-%012d", c.getLong(0)));
                o.put("item_type", c.getInt(1));
                o.put("item_id", c.getInt(2));
                o.put("live_id", "");
                o.put("name", c.getString(4));
                o.put("comment", c.getString(5));
                o.put("num", c.getInt(3));
                o.put("get_time", c.getString(6));
                o.put("receipt_limit_time", JSONObject.NULL);
                o.put("receipted_time", c.isNull(7) ? JSONObject.NULL : c.getString(7));
                o.put("life_time_type", 0);
                o.put("life_time_days", JSONObject.NULL);
                o.put("life_time_date", JSONObject.NULL);
                o.put("exchange_item_data", JSONObject.NULL);
                o.put("error_code", "");
                o.put("error_message", "");
                o.put("error_title", "");
                arr.put(o);
            }
        } catch (Exception e) {
            Log.w(TAG, "getPresentItems err: " + e);
        }
        return arr;
    }

    public synchronized JSONArray claimPresentByUuid(String uuid) {
        JSONArray claimed = new JSONArray();
        long id = parsePresentId(uuid);
        if (id <= 0) return claimed;
        try (Cursor c = saveDb.rawQuery(
            "SELECT id, item_type, item_id, num, name, comment, created_at FROM present_box WHERE id=? AND received=0",
            new String[]{String.valueOf(id)})) {
            if (c.moveToFirst()) {
                saveDb.execSQL("UPDATE present_box SET received=1, received_at=? WHERE id=?",
                    new Object[]{ConfigStore.SERVER_DATE_ISO, id});
                JSONObject o = new JSONObject();
                o.put("d_present_boxes_id", uuid);
                o.put("item_type", c.getInt(1));
                o.put("item_id", c.getInt(2));
                o.put("live_id", "");
                o.put("name", c.getString(4));
                o.put("comment", c.getString(5));
                o.put("num", c.getInt(3));
                o.put("get_time", c.getString(6));
                o.put("receipt_limit_time", JSONObject.NULL);
                o.put("receipted_time", ConfigStore.SERVER_DATE_ISO);
                o.put("life_time_type", 1);
                o.put("life_time_days", JSONObject.NULL);
                o.put("life_time_date", JSONObject.NULL);
                claimed.put(o);
            }
        } catch (Exception ignored) {}
        return claimed;
    }

    public synchronized JSONArray claimAllPresents() {
        JSONArray items = getPresentItems(false);
        if (items.length() > 0) {
            saveDb.execSQL("UPDATE present_box SET received=1, received_at=? WHERE received=0",
                new Object[]{ConfigStore.SERVER_DATE_ISO});
        }
        return items;
    }

    private long parsePresentId(String uuid) {
        if (uuid == null) return -1;
        int dash = uuid.lastIndexOf('-');
        try {
            return Long.parseLong(dash >= 0 ? uuid.substring(dash + 1) : uuid);
        } catch (Exception e) {
            return -1;
        }
    }

    public int countTable(String table) {
        if (masterDb == null) return 0;
        try (Cursor c = masterDb.rawQuery("SELECT COUNT(*) FROM \"" + table + "\"", null)) {
            if (c.moveToFirst()) return c.getInt(0);
        } catch (Exception ignored) {}
        return 0;
    }

    public List<Integer> getAllMasterIds(String table) {
        List<Integer> list = new ArrayList<>();
        if (masterDb == null) return list;
        try (Cursor c = masterDb.rawQuery("SELECT Id FROM \"" + table + "\" ORDER BY Id", null)) {
            while (c.moveToNext()) list.add(c.getInt(0));
        } catch (Exception ignored) {}
        return list;
    }

    public synchronized int countSaveTable(String table) {
        try (Cursor c = saveDb.rawQuery("SELECT COUNT(*) FROM \"" + table + "\"", null)) {
            if (c.moveToFirst()) return c.getInt(0);
        } catch (Exception ignored) {}
        return 0;
    }

    public synchronized byte[] exportSaveDbBytes() throws Exception {
        // Flush any WAL pages before reading raw SQLite bytes
        try { saveDb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).close(); } catch (Exception ignored) {}
        try (java.io.FileInputStream fis = new java.io.FileInputStream(saveDbFile);
             java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = fis.read(buf)) > 0) bos.write(buf, 0, r);
            return bos.toByteArray();
        }
    }

    public synchronized boolean importSaveDbBytes(byte[] data) {
        if (data == null || data.length < 100) return false;
        String magic = new String(data, 0, 16, java.nio.charset.StandardCharsets.US_ASCII);
        if (!magic.startsWith("SQLite format 3")) return false;
        File tmp = new File(saveDbFile.getParentFile(), "player_save_import.tmp");
        try {
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                fos.write(data);
            }
            if (saveDb != null && saveDb.isOpen()) saveDb.close();
            new File(saveDbFile.getAbsolutePath() + "-wal").delete();
            new File(saveDbFile.getAbsolutePath() + "-shm").delete();
            new File(saveDbFile.getAbsolutePath() + "-journal").delete();
            if (saveDbFile.exists()) saveDbFile.delete();
            if (!tmp.renameTo(saveDbFile)) {
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(saveDbFile)) {
                    fos.write(data);
                }
                tmp.delete();
            }
            saveDb = SQLiteDatabase.openOrCreateDatabase(saveDbFile, null);
            initSaveSchema();
            return true;
        } catch (Exception e) {
            Log.e(TAG, "importSaveDbBytes failed: " + e, e);
            try {
                saveDb = SQLiteDatabase.openOrCreateDatabase(saveDbFile, null);
                initSaveSchema();
            } catch (Exception ignored) {}
            return false;
        }
    }
}
