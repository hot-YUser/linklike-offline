package com.linklike.offline;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * M2 RhythmGame (スクールアイドルショウ) OpenAPI route handler.
 * Covers all 18 /v1/rhythm_game*, /v1/rhythm_game_deck*, /v1/rhythm_game_live*,
 * and /v1/rhythm_game_grand_prix* routes with full SQLite persistence in player_save.db.
 */
public final class RhythmGameHandler {
    private final SaveStore store;
    private final M1ApiHandler m1;
    private final ConfigStore config;

    // Active live session state
    private volatile int activeMusicId = 103103;
    private volatile int activeDifficulty = 2;
    private volatile int activeDeckNo = 1;
    private volatile int activeGpSeriesId = 0;

    public RhythmGameHandler(SaveStore store, M1ApiHandler m1, ConfigStore config) {
        this.store = store;
        this.m1 = m1;
        this.config = config;
    }

    public JSONObject handle(String path, JSONObject req) throws Exception {
        switch (path) {
            case "/v1/rhythm_game/home":
                return handleHome();
            case "/v1/rhythm_game/set_music":
                return handleSetMusic(req);
            case "/v1/rhythm_game/receive_class_mission":
                return handleReceiveClassMission(req);
            case "/v1/rhythm_game/receive_total_mission":
                return handleReceiveTotalMission();

            case "/v1/rhythm_game_deck/modify_deck_list":
                return handleModifyDeckList(req);
            case "/v1/rhythm_game_deck/set_deck_name":
                return handleSetDeckName(req);
            case "/v1/rhythm_game_deck/set_reset_deck":
                return handleResetDeck(req);

            case "/v1/rhythm_game_live/set_start":
                return handleLiveSetStart(req);
            case "/v1/rhythm_game_live/set_finish":
                return handleLiveSetFinish(req);
            case "/v1/rhythm_game_live/set_retire":
                return new JSONObject();

            case "/v1/rhythm_game_grand_prix/top":
                return handleGpTop(req);
            case "/v1/rhythm_game_grand_prix/set_deck":
                return handleGpSetDeck(req);
            case "/v1/rhythm_game_grand_prix/set_center":
            case "/v1/rhythm_game_grand_prix/set_position":
                return handleGpSetDeck(req);
            case "/v1/rhythm_game_grand_prix/set_reset":
            case "/v1/rhythm_game_grand_prix/set_retire_live":
                return new JSONObject();
            case "/v1/rhythm_game_grand_prix/set_start_live":
                activeGpSeriesId = req.optInt("grand_prix_rhythm_game_series_id", 0);
                activeMusicId = req.optInt("music_id", 103103);
                activeDifficulty = req.optInt("music_score_difficulty", 2);
                return new JSONObject();
            case "/v1/rhythm_game_grand_prix/set_finish_live":
                return handleGpFinishLive(req);

            default:
                return null;
        }
    }

    private JSONObject handleHome() throws Exception {
        JSONArray cardList = new JSONObject(m1.getOrBuildCardListJson()).getJSONArray("user_card_data_list");
        Map<String, long[]> scoreMap = loadScoreMap();
        JSONArray musicList = buildAllMusicList(scoreMap);
        JSONArray deckList = loadOrInitDecks(cardList);

        long[] stats = computeClassStats(scoreMap);
        JSONArray classMissions = new JSONArray();
        for (int ct = 1; ct <= 3; ct++) {
            JSONObject cm = new JSONObject();
            cm.put("condition_type", ct);
            long prog = config.maxAllLevels ? Math.max(stats[ct], maxClassMissionGoal(ct)) : stats[ct];
            cm.put("progress_num", prog);
            int recvOrder = (config.missionsDefaultCompleted || config.maxAllLevels)
                ? maxClassMissionOrder(ct)
                : Integer.parseInt(store.getKv("rg_class_recv_" + ct, "0"));
            cm.put("received_order", recvOrder);
            classMissions.put(cm);
        }

        JSONArray fanLevels = new JSONArray();
        int memFanLv = store.getEffectiveMemberFanLevel(config);
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Characters ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    JSONObject fl = new JSONObject();
                    fl.put("characters_id", c.getInt(0));
                    fl.put("member_fanlevel", memFanLv);
                    fanLevels.put(fl);
                }
            }
        }

        JSONArray friends = buildNpcFriendCards(cardList);

        JSONObject res = new JSONObject();
        res.put("music_list", musicList);
        res.put("rhythm_game_deck_list", deckList);
        res.put("card_data_list", cardList);
        res.put("class_mission_list", classMissions);
        int totalRecv = config.missionsDefaultCompleted
            ? maxTotalMissionOrder()
            : Integer.parseInt(store.getKv("rg_total_recv", "0"));
        res.put("received_total_mission_order", totalRecv);
        res.put("rhythm_game_star_total_count", (int) stats[0]);
        res.put("member_fanlevel_list", fanLevels);
        res.put("friend_card_list", friends);
        res.put("auto_play_ticket_info", buildAutoPlayTickets());
        return res;
    }

    private JSONObject handleSetMusic(JSONObject req) throws Exception {
        int musicId = req.optInt("music_id", 103103);
        Map<String, long[]> scoreMap = loadScoreMap();
        JSONObject info = buildSingleMusicInfo(musicId, scoreMap);
        JSONObject res = new JSONObject();
        res.put("music_info", info);
        res.put("consumed_item", JSONObject.NULL);
        return res;
    }

    private JSONObject handleModifyDeckList(JSONObject req) throws Exception {
        JSONArray mods = req.optJSONArray("modify_deck_list");
        if (mods != null) {
            SQLiteDatabase sdb = store.save();
            for (int i = 0; i < mods.length(); i++) {
                JSONObject d = mods.getJSONObject(i);
                int deckNo = d.optInt("deck_no", 1);
                JSONArray cards = d.optJSONArray("deck_card_list");
                String curName = getDeckName(deckNo);
                Map<Integer, String> slotCards = new HashMap<>();
                if (cards != null) {
                    for (int j = 0; j < cards.length(); j++) {
                        JSONObject c = cards.getJSONObject(j);
                        int slotNo = c.optInt("slot_no", j + 1);
                        slotCards.put(slotNo, c.optString("d_card_datas_id", ""));
                    }
                }
                JSONArray stored = new JSONArray();
                for (int s = 1; s <= 6; s++) {
                    JSONObject entry = new JSONObject();
                    entry.put("rhythm_game_deck_cards_id", String.format("00000000-0000-4000-a%03d-%012d", deckNo, s));
                    entry.put("d_card_datas_id", slotCards.containsKey(s) ? slotCards.get(s) : "");
                    entry.put("slot_no", s);
                    stored.put(entry);
                }
                synchronized (store) {
                    sdb.execSQL(
                        "INSERT OR REPLACE INTO decks(deck_kind, deck_index, name, data_json) VALUES('rhythm', ?, ?, ?)",
                        new Object[]{deckNo, curName, stored.toString()}
                    );
                }
            }
        }
        return new JSONObject();
    }

    private JSONObject handleSetDeckName(JSONObject req) throws Exception {
        int deckNo = req.optInt("deck_no", 1);
        String name = req.optString("name", "デッキ" + deckNo);
        synchronized (store) {
            store.save().execSQL(
                "UPDATE decks SET name=? WHERE deck_kind='rhythm' AND deck_index=?",
                new Object[]{name, deckNo}
            );
        }
        return new JSONObject();
    }

    private JSONObject handleResetDeck(JSONObject req) throws Exception {
        int deckNo = req.optInt("deck_no", 1);
        synchronized (store) {
            store.save().execSQL("DELETE FROM decks WHERE deck_kind='rhythm' AND deck_index=?", new Object[]{deckNo});
        }
        return new JSONObject();
    }

    private JSONObject handleLiveSetStart(JSONObject req) throws Exception {
        activeMusicId = req.optInt("music_id", 103103);
        activeDifficulty = req.optInt("music_score_difficulty", 2);
        activeDeckNo = req.optInt("use_slot_no", 1);
        return new JSONObject();
    }

    private JSONObject handleLiveSetFinish(JSONObject req) throws Exception {
        int musicId = activeMusicId;
        int diff = activeDifficulty;
        long score = req.optLong("score", 0L);
        int techScore = req.optInt("technical_score", 0);
        boolean isAuto = req.optBoolean("enable_auto", false);

        int[] maxCombos = getMusicMaxCombos(musicId);
        int chartMaxCombo = (diff >= 1 && diff <= 4 && maxCombos[diff - 1] > 0) ? maxCombos[diff - 1] : 200;

        // Compute max combo & clear lamp from notes_result_list
        int bestRunCombo = 0;
        int curCombo = 0;
        int missOrBad = 0;
        int nonPerfect = 0;
        JSONArray notes = req.optJSONArray("notes_result_list");
        if (notes != null && notes.length() > 0) {
            for (int i = 0; i < notes.length(); i++) {
                JSONObject n = notes.optJSONObject(i);
                if (n == null) continue;
                int j = n.optInt("judgement_result", 4);
                // 0=Miss, 1=Bad, 2=Good, 3=Great, 4=Perfect, 5=PerfectPlus
                if (j >= 2) {
                    curCombo++;
                    if (curCombo > bestRunCombo) bestRunCombo = curCombo;
                } else {
                    curCombo = 0;
                    missOrBad++;
                }
                if (j < 4) nonPerfect++;
            }
        } else {
            bestRunCombo = chartMaxCombo;
        }

        int runClearStatus = 1; // Clear
        if (!isAuto && notes != null && notes.length() > 0 && missOrBad == 0) {
            runClearStatus = (nonPerfect == 0) ? 3 : 2; // 3=AP, 2=FC
        } else if (!isAuto && bestRunCombo >= chartMaxCombo && chartMaxCombo > 0) {
            runClearStatus = (nonPerfect == 0) ? 3 : 2;
        }

        Map<String, long[]> beforeMap = loadScoreMap();
        long[] beforeStats = computeClassStats(beforeMap);

        long prevHighScore = getMusicHighScore(musicId, beforeMap);
        long[] prevDiff = beforeMap.get(musicId + ":" + diff);
        int prevTech = prevDiff != null ? (int) prevDiff[1] : 0;
        int prevCombo = prevDiff != null ? (int) prevDiff[2] : 0;
        int prevLamp = prevDiff != null ? (int) prevDiff[3] : 0;

        long newHighScore = Math.max(prevHighScore, score);
        int newTech = Math.max(prevTech, techScore);
        int newCombo = Math.max(prevCombo, bestRunCombo);
        int newLamp = Math.max(prevLamp, runClearStatus);

        synchronized (store) {
            store.save().execSQL(
                "INSERT INTO rhythm_scores(music_id, difficulty, high_score, technical_score, max_combo, clear_rank, full_combo, all_perfect, play_count) " +
                "VALUES(?, ?, ?, ?, ?, ?, ?, ?, 1) " +
                "ON CONFLICT(music_id, difficulty) DO UPDATE SET " +
                "high_score = MAX(high_score, excluded.high_score), " +
                "technical_score = MAX(technical_score, excluded.technical_score), " +
                "max_combo = MAX(max_combo, excluded.max_combo), " +
                "clear_rank = MAX(clear_rank, excluded.clear_rank), " +
                "full_combo = MAX(full_combo, excluded.full_combo), " +
                "all_perfect = MAX(all_perfect, excluded.all_perfect), " +
                "play_count = play_count + 1",
                new Object[]{musicId, diff, score, techScore, bestRunCombo, runClearStatus, runClearStatus >= 2 ? 1 : 0, runClearStatus >= 3 ? 1 : 0}
            );
        }
        store.incrementMusicPlay(musicId);

        Map<String, long[]> afterMap = loadScoreMap();
        long[] afterStats = computeClassStats(afterMap);

        long masteryExpBefore = config.maxAllLevels ? 250300L : 1000L;
        long masteryExpAfter = config.maxAllLevels ? 250300L : 1030L;
        JSONObject mastery = new JSONObject();
        mastery.put("music_id", musicId);
        mastery.put("music_mastery_exp_before", masteryExpBefore);
        mastery.put("music_mastery_exp_after", masteryExpAfter);
        mastery.put("own_status", 2); // MusicOwnStatusOwned

        JSONObject scoreMission = new JSONObject();
        scoreMission.put("high_score_before", prevHighScore);
        scoreMission.put("high_score_after", newHighScore);
        scoreMission.put("high_score_achievement_status_before", scoreRank(prevHighScore));
        scoreMission.put("high_score_achievement_status_after", scoreRank(newHighScore));
        scoreMission.put("max_combo_before", prevCombo);
        scoreMission.put("max_combo_after", newCombo);
        scoreMission.put("combo_achievement_status_before", comboRank(prevCombo, chartMaxCombo));
        scoreMission.put("combo_achievement_status_after", comboRank(newCombo, chartMaxCombo));
        scoreMission.put("technical_score_before", prevTech);
        scoreMission.put("technical_score_after", newTech);
        scoreMission.put("reward_list", new JSONArray());

        JSONArray classProgress = new JSONArray();
        for (int ct = 1; ct <= 3; ct++) {
            long goal = config.maxAllLevels ? maxClassMissionGoal(ct) : 0L;
            JSONObject cp = new JSONObject();
            cp.put("condition_type", ct);
            cp.put("progress_before", config.maxAllLevels ? Math.max(beforeStats[ct], goal) : beforeStats[ct]);
            cp.put("progress_after", config.maxAllLevels ? Math.max(afterStats[ct], goal) : afterStats[ct]);
            classProgress.put(cp);
        }

        JSONObject res = new JSONObject();
        res.put("music_mastery_level_result", mastery);
        res.put("drop_reward_list", new JSONArray());
        res.put("music_score_mission_result", scoreMission);
        res.put("clear_status", runClearStatus);
        res.put("class_mission_progress_list", classProgress);
        res.put("auto_play_ticket_info", buildAutoPlayTickets());
        res.put("rhythm_game_star_total_count", (int) afterStats[0]);
        res.put("applied_campaign_types", new JSONArray());
        return res;
    }

    private JSONObject handleReceiveClassMission(JSONObject req) throws Exception {
        int ct = req.optInt("target_condition_type", 1);
        Map<String, long[]> scoreMap = loadScoreMap();
        long[] stats = computeClassStats(scoreMap);
        long rawProg = (ct >= 1 && ct <= 3) ? stats[ct] : 0;
        long progress = config.maxAllLevels ? Math.max(rawProg, maxClassMissionGoal(ct)) : rawProg;
        int prevOrder = (config.missionsDefaultCompleted || config.maxAllLevels)
            ? maxClassMissionOrder(ct)
            : Integer.parseInt(store.getKv("rg_class_recv_" + ct, "0"));
        int maxOrder = prevOrder;
        JSONArray ids = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT Id, OrderId, GoalCount FROM RhythmGameClassDatas WHERE RhythmGameConditionType=? AND OrderId>? ORDER BY OrderId",
                new String[]{String.valueOf(ct), String.valueOf(prevOrder)})) {
                while (c.moveToNext()) {
                    if (progress >= c.getLong(2)) {
                        ids.put(c.getInt(0));
                        maxOrder = c.getInt(1);
                    }
                }
            }
        }
        store.setKv("rg_class_recv_" + ct, String.valueOf(maxOrder));
        JSONObject info = new JSONObject();
        info.put("condition_type", ct);
        info.put("progress_num", progress);
        info.put("received_order", maxOrder);
        return M1ApiHandler.obj("received_class_data_ids", ids, "class_mission_info", info);
    }

    private JSONObject handleReceiveTotalMission() throws Exception {
        int r1 = Integer.parseInt(store.getKv("rg_class_recv_1", "0"));
        int r2 = Integer.parseInt(store.getKv("rg_class_recv_2", "0"));
        int r3 = Integer.parseInt(store.getKv("rg_class_recv_3", "0"));
        int minOrder = Math.min(r1, Math.min(r2, r3));
        int prevOrder = Integer.parseInt(store.getKv("rg_total_recv", "0"));
        int maxOrder = prevOrder;
        JSONArray ids = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT Id, OrderId, ConditionRhythmGameClassDatasOrderId FROM RhythmGameTotalMissions WHERE OrderId>? ORDER BY OrderId",
                new String[]{String.valueOf(prevOrder)})) {
                while (c.moveToNext()) {
                    if (minOrder >= c.getInt(2)) {
                        ids.put(c.getInt(0));
                        maxOrder = c.getInt(1);
                    }
                }
            }
        }
        store.setKv("rg_total_recv", String.valueOf(maxOrder));
        return M1ApiHandler.obj("received_total_mission_ids", ids, "received_total_mission_order", maxOrder);
    }

    private JSONObject handleGpTop(JSONObject req) throws Exception {
        JSONObject res = new JSONObject();
        res.put("series_list", new JSONArray());
        res.put("ranking", 1);
        res.put("ranking_score", 0L);
        res.put("rank_display_type", 0);
        res.put("daily_total_grand_prix_point", 0L);
        res.put("personal_ranking_info", M1ApiHandler.obj("personal_total_point", 0L, "personal_ranking", 1));
        res.put("circle_ranking_info", M1ApiHandler.obj("search_guild_key", "", "guild_name", "", "guild_total_point", 0L, "guild_ranking", 0, "within_guild_ranking", 0));
        res.put("status", 1);
        res.put("predicated_ranking_score_info", JSONObject.NULL);
        res.put("get_points", new JSONArray());
        return res;
    }

    private JSONObject handleGpSetDeck(JSONObject req) throws Exception {
        JSONArray out = new JSONArray();
        JSONArray in = req.optJSONArray("deck_card_list");
        if (in != null) {
            for (int i = 0; i < in.length(); i++) {
                JSONObject c = in.getJSONObject(i);
                JSONObject o = new JSONObject();
                o.put("series_deck_card_datas_id", c.optString("series_deck_card_datas_id", "gp-slot-" + i));
                o.put("d_card_datas_id", c.optString("d_card_datas_id", ""));
                o.put("slot_no", c.optInt("slot_no", i + 1));
                o.put("is_center", c.optBoolean("is_center", i == 0));
                out.put(o);
            }
        }
        return M1ApiHandler.obj("deck_card_list", out);
    }

    private JSONObject handleGpFinishLive(JSONObject req) throws Exception {
        JSONObject fin = handleLiveSetFinish(req);
        fin.put("grand_prix_point_info", M1ApiHandler.obj(
            "point", req.optLong("score", 0L),
            "point_bonus_list", new JSONArray(),
            "before_point", 0L
        ));
        return fin;
    }

    // --- Helpers ---

    private int maxClassMissionOrder(int ct) {
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return 0;
        try (Cursor c = mdb.rawQuery(
            "SELECT COALESCE(MAX(OrderId), 0) FROM RhythmGameClassDatas WHERE RhythmGameConditionType=?",
            new String[]{String.valueOf(ct)})) {
            if (c.moveToFirst()) return c.getInt(0);
        } catch (Exception ignored) {}
        return 0;
    }

    private long maxClassMissionGoal(int ct) {
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return 0L;
        try (Cursor c = mdb.rawQuery(
            "SELECT COALESCE(MAX(GoalCount), 0) FROM RhythmGameClassDatas WHERE RhythmGameConditionType=?",
            new String[]{String.valueOf(ct)})) {
            if (c.moveToFirst()) return c.getLong(0);
        } catch (Exception ignored) {}
        return 0L;
    }

    private int maxTotalMissionOrder() {
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return 0;
        try (Cursor c = mdb.rawQuery("SELECT COALESCE(MAX(OrderId), 0) FROM RhythmGameTotalMissions", null)) {
            if (c.moveToFirst()) return c.getInt(0);
        } catch (Exception ignored) {}
        return 0;
    }

    private Map<String, long[]> loadScoreMap() {
        // key = "musicId:diff" -> [high_score, technical_score, max_combo, clear_rank, play_count]
        Map<String, long[]> map = new HashMap<>();
        try (Cursor c = store.save().rawQuery(
            "SELECT music_id, difficulty, high_score, technical_score, max_combo, clear_rank, play_count FROM rhythm_scores", null)) {
            while (c.moveToNext()) {
                map.put(c.getInt(0) + ":" + c.getInt(1), new long[]{
                    c.getLong(2), (long) c.getDouble(3), c.getInt(4), c.getInt(5), c.getInt(6)
                });
            }
        } catch (Exception ignored) {}
        return map;
    }

    private JSONArray buildAllMusicList(Map<String, long[]> scoreMap) throws Exception {
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return list;
        try (Cursor c = mdb.rawQuery(
            "SELECT Id, NormalMaxCombo, HardMaxCombo, ExpertMaxCombo, MasterMaxCombo FROM MusicScores ORDER BY Id", null)) {
            while (c.moveToNext()) {
                int mid = c.getInt(0);
                int[] mc = new int[]{c.getInt(1), c.getInt(2), c.getInt(3), c.getInt(4)};
                list.put(buildMusicObject(mid, mc, scoreMap));
            }
        }
        return list;
    }

    private JSONObject buildSingleMusicInfo(int musicId, Map<String, long[]> scoreMap) throws Exception {
        return buildMusicObject(musicId, getMusicMaxCombos(musicId), scoreMap);
    }

    private JSONObject buildMusicObject(int musicId, int[] maxCombos, Map<String, long[]> scoreMap) throws Exception {
        long bestHighScore = 0;
        JSONArray scores = new JSONArray();
        for (int diff = 1; diff <= 4; diff++) {
            long[] row = scoreMap.get(musicId + ":" + diff);
            long hs = row != null ? row[0] : 0;
            int tech = row != null ? (int) row[1] : 0;
            int combo = row != null ? (int) row[2] : 0;
            int lamp = row != null ? (int) row[3] : 0;
            if (hs > bestHighScore) bestHighScore = hs;
            int chartMax = (maxCombos != null && diff - 1 < maxCombos.length && maxCombos[diff - 1] > 0) ? maxCombos[diff - 1] : 200;

            JSONObject ms = new JSONObject();
            ms.put("difficulty", diff);
            ms.put("technical_score", tech);
            ms.put("best_combo", combo);
            ms.put("combo_achievement_status", comboRank(combo, chartMax));
            ms.put("clear_lamp", lamp);
            scores.put(ms);
        }
        JSONObject m = new JSONObject();
        m.put("music_id", musicId);
        m.put("music_scores", scores);
        m.put("high_score", bestHighScore);
        m.put("high_score_achievement_status", scoreRank(bestHighScore));
        m.put("music_mastery_level", store.getEffectiveMusicMasteryLevel(config));
        return m;
    }

    private int[] getMusicMaxCombos(int musicId) {
        int[] out = new int[]{200, 350, 500, 700};
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT NormalMaxCombo, HardMaxCombo, ExpertMaxCombo, MasterMaxCombo FROM MusicScores WHERE Id=?",
                new String[]{String.valueOf(musicId)})) {
                if (c.moveToFirst()) {
                    out[0] = c.getInt(0);
                    out[1] = c.getInt(1);
                    out[2] = c.getInt(2);
                    out[3] = c.getInt(3);
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    private JSONArray loadOrInitDecks(JSONArray cardList) throws Exception {
        // Pick 6 main-cast starter UR cards (Kaho, Kozue, Sayaka, Tsuzuri, Rurino, Megumi)
        int[] mainChars = new int[]{1031, 1021, 1032, 1022, 1033, 1023};
        List<String> starterIds = new ArrayList<>();
        for (int ch : mainChars) {
            for (int i = cardList.length() - 1; i >= 0; i--) {
                JSONObject c = cardList.getJSONObject(i);
                if (c.optInt("character_id", 0) == ch) {
                    starterIds.add(c.getString("d_card_datas_id"));
                    break;
                }
            }
        }
        for (int i = 0; i < cardList.length() && starterIds.size() < 6; i++) {
            String did = cardList.getJSONObject(i).getString("d_card_datas_id");
            if (!starterIds.contains(did)) starterIds.add(did);
        }

        Map<Integer, String[]> saved = new HashMap<>();
        try (Cursor c = store.save().rawQuery(
            "SELECT deck_index, name, data_json FROM decks WHERE deck_kind='rhythm' ORDER BY deck_index", null)) {
            while (c.moveToNext()) {
                saved.put(c.getInt(0), new String[]{c.getString(1), c.getString(2)});
            }
        }

        JSONArray out = new JSONArray();
        for (int d = 1; d <= 10; d++) {
            JSONObject deck = new JSONObject();
            deck.put("rhythm_game_deck_id", String.format("00000000-0000-4000-b000-%012d", d));
            deck.put("deck_no", d);
            if (saved.containsKey(d)) {
                String[] pair = saved.get(d);
                deck.put("name", pair[0]);
                JSONArray dc = new JSONArray(pair[1]);
                // RhythmGame.Deck ctor ALWAYS requires 6 slots (slot_no 1..6)
                for (int s = dc.length() + 1; s <= 6; s++) {
                    JSONObject slot = new JSONObject();
                    slot.put("rhythm_game_deck_cards_id", String.format("00000000-0000-4000-a%03d-%012d", d, s));
                    slot.put("d_card_datas_id", "");
                    slot.put("slot_no", s);
                    dc.put(slot);
                }
                deck.put("deck_card_list", dc);
            } else {
                String dName = "デッキ" + d;
                JSONArray dc = new JSONArray();
                for (int s = 0; s < 6; s++) {
                    JSONObject slot = new JSONObject();
                    slot.put("rhythm_game_deck_cards_id", String.format("00000000-0000-4000-a%03d-%012d", d, s + 1));
                    slot.put("d_card_datas_id", (d == 1 && s < starterIds.size()) ? starterIds.get(s) : "");
                    slot.put("slot_no", s + 1);
                    dc.put(slot);
                }
                if (d == 1) {
                    synchronized (store) {
                        store.save().execSQL(
                            "INSERT OR IGNORE INTO decks(deck_kind, deck_index, name, data_json) VALUES('rhythm', ?, ?, ?)",
                            new Object[]{d, dName, dc.toString()}
                        );
                    }
                }
                deck.put("name", dName);
                deck.put("deck_card_list", dc);
            }
            out.put(deck);
        }
        return out;
    }

    private String getDeckName(int deckNo) {
        try (Cursor c = store.save().rawQuery(
            "SELECT name FROM decks WHERE deck_kind='rhythm' AND deck_index=?",
            new String[]{String.valueOf(deckNo)})) {
            if (c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        return "デッキ" + deckNo;
    }

    public static JSONArray buildNpcFriendCards(JSONArray cardList) throws Exception {
        JSONArray friends = new JSONArray();
        int[] npcChars = new int[]{1031, 1032, 1033, 1021, 1022, 1023, 1041, 1042, 1043, 1051, 1052};
        String[] npcNames = new String[]{
            "花帆サポート", "さやかサポート", "瑠璃乃サポート",
            "梢サポート", "綴理サポート", "慈サポート",
            "吟子サポート", "小鈴サポート", "姫芽サポート",
            "セラスサポート", "泉サポート"
        };
        int npcSeq = 0;
        for (int i = 0; i < npcChars.length; i++) {
            List<JSONObject> candidates = new ArrayList<>();
            for (int j = 0; j < cardList.length(); j++) {
                JSONObject c = cardList.getJSONObject(j);
                if (c.optInt("character_id", 0) != npcChars[i]) continue;
                int cid = c.optInt("card_datas_id", 0);
                // Prefer standard UR/LR/DR cards (< 19000000) with high level
                if (cid < 19000000 && c.optInt("max_style_level", 0) >= 120) {
                    candidates.add(c);
                }
            }
            if (candidates.isEmpty()) {
                for (int j = 0; j < cardList.length(); j++) {
                    JSONObject c = cardList.getJSONObject(j);
                    if (c.optInt("character_id", 0) == npcChars[i]) candidates.add(c);
                }
            }
            if (candidates.isEmpty()) continue;
            // Pick up to 2 distinct CardSeries per member, avoiding the very last entry used by starter decks
            int count = Math.min(2, candidates.size());
            for (int k = 0; k < count; k++) {
                int idx = (candidates.size() >= 3)
                    ? Math.max(0, candidates.size() - 2 - k)
                    : k;
                JSONObject card = candidates.get(idx);
                npcSeq++;
                JSONObject friendCard = new JSONObject(card.toString());
                friendCard.put("d_card_datas_id", String.format("00000000-0000-4000-f000-%012d", npcSeq));
                JSONObject f = new JSONObject();
                f.put("player_id", String.valueOf(200000000 + npcSeq));
                f.put("name", k == 0 ? npcNames[i] : (npcNames[i] + "Ⅱ"));
                f.put("fan_level", 999L);
                f.put("profile_icon_parts_info", "");
                f.put("friend_status", 1); // FollowFriendStatusFollowAndCircleFriend
                f.put("friend_card_info", friendCard);
                friends.put(f);
            }
        }
        return friends;
    }

    private JSONObject buildAutoPlayTickets() throws Exception {
        JSONObject o = new JSONObject();
        o.put("num", 99L);
        o.put("max", 99L);
        o.put("next_reset_time", ConfigStore.ENDLESS_DATE_ISO);
        return o;
    }

    private long getMusicHighScore(int musicId, Map<String, long[]> scoreMap) {
        long best = 0;
        for (int d = 1; d <= 4; d++) {
            long[] r = scoreMap.get(musicId + ":" + d);
            if (r != null && r[0] > best) best = r[0];
        }
        return best;
    }

    private long[] computeClassStats(Map<String, long[]> scoreMap) {
        // [0]=totalStars, [1]=totalClearCount, [2]=totalScoreSum, [3]=highScoreTotalSum
        long totalClear = 0;
        long totalScore = 0;
        long totalStars = 0;
        Map<Integer, Long> bestByMusic = new HashMap<>();
        for (Map.Entry<String, long[]> e : scoreMap.entrySet()) {
            String[] ks = e.getKey().split(":");
            int mid = Integer.parseInt(ks[0]);
            long[] v = e.getValue();
            if (v[3] >= 1) totalClear += Math.max(1, v[4]);
            totalScore += v[0] * Math.max(1, v[4]);
            totalStars += scoreRank(v[0]) + (v[3] >= 2 ? 2 : (v[3] >= 1 ? 1 : 0));
            Long cur = bestByMusic.get(mid);
            if (cur == null || v[0] > cur) bestByMusic.put(mid, v[0]);
        }
        long highScoreSum = 0;
        for (long b : bestByMusic.values()) highScoreSum += b;
        return new long[]{totalStars, totalClear, totalScore, highScoreSum};
    }

    private static int scoreRank(long score) {
        if (score >= 10000000L) return 4; // S
        if (score >= 5000000L) return 3;  // A
        if (score >= 1500000L) return 2;  // B
        if (score >= 500000L) return 1;   // C
        return 0;
    }

    private static int comboRank(int combo, int maxCombo) {
        if (maxCombo <= 0 || combo <= 0) return 0;
        int pct = (combo * 100) / maxCombo;
        if (pct >= 100) return 4;
        if (pct >= 60) return 3;
        if (pct >= 40) return 2;
        if (pct >= 20) return 1;
        return 0;
    }
}
