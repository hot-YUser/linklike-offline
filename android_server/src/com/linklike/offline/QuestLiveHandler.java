package com.linklike.offline;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * M3 School Idol Stage (QuestLive) & User Deck handler.
 * Covers /v1/out_quest_live/* (Standard 60 areas / 900 stages, Dream 26 series / 130 stages,
 * Daily 5 series / 25 stages, Grade, MusicLearning 236 musics / 1888 stages),
 * /v1/in_quest_live/* (get_live_info, set_start, set_finish, set_retire, skip_quest),
 * and /v1/user/deck/* (persistent 10 decks with main + side styles).
 */
public final class QuestLiveHandler {
    private final SaveStore store;
    private final M1ApiHandler m1;
    private final ConfigStore config;

    // Active quest live session keyed by quest_live_id
    private volatile String activeQuestLiveId = "";
    private volatile int activeQuestType = 1;
    private volatile int activeStageId = 103010101;
    private volatile int activeMusicId = 103102;
    private volatile int activeDeckNo = 1;
    private volatile long lastScore = 0;
    private volatile long prevBestScore = 0;

    public QuestLiveHandler(SaveStore store, M1ApiHandler m1, ConfigStore config) {
        this.store = store;
        this.m1 = m1;
        this.config = config;
    }

    public JSONObject handle(String path, JSONObject req) throws Exception {
        if (path.startsWith("/v1/user/deck/")) {
            return handleDeck(path, req);
        }
        if (path.startsWith("/v1/in_quest_live/")) {
            return handleInQuestLive(path, req);
        }
        if (path.startsWith("/v1/out_quest_live/")) {
            return handleOutQuestLive(path, req);
        }
        if (path.startsWith("/v1/box_event/")) {
            return handleBoxEvent(path, req);
        }
        return null;
    }

    // ==================== USER DECKS ====================

    private JSONObject handleDeck(String path, JSONObject req) throws Exception {
        JSONArray cards = new JSONObject(m1.getOrBuildCardListJson()).getJSONArray("user_card_data_list");
        switch (path) {
            case "/v1/user/deck/get_list": {
                JSONArray decks = loadOrInitQuestDecks(cards);
                return M1ApiHandler.obj(
                    "deck_list", decks,
                    "user_card_data_list", cards,
                    "rental_deck_list", new JSONArray(),
                    "rental_card_data_list", new JSONArray()
                );
            }
            case "/v1/user/deck/get_card_list":
                return M1ApiHandler.obj(
                    "user_card_data_list", cards,
                    "main_d_card_datas_id", "",
                    "side1_d_card_datas_id", "",
                    "side2_d_card_datas_id", ""
                );
            case "/v1/user/deck/modify_deck_list": {
                JSONArray mods = req.optJSONArray("modify_deck_list");
                if (mods != null) {
                    for (int i = 0; i < mods.length(); i++) {
                        saveQuestDeck(mods.getJSONObject(i));
                    }
                }
                return M1ApiHandler.obj("deck_list", loadOrInitQuestDecks(cards));
            }
            case "/v1/user/deck/set_deck": {
                JSONObject d = req.optJSONObject("deck_data");
                if (d != null) saveQuestDeck(d);
                return M1ApiHandler.obj("result", true);
            }
            case "/v1/user/deck/set_copy_deck":
            case "/v1/user/deck/set_delete_deck":
            case "/v1/user/deck/set_position":
            case "/v1/user/deck/set_side_style":
            case "/v1/user/deck/remove_side_style":
            case "/v1/user/deck/notify_auto_deck":
                return M1ApiHandler.obj("result", true);
            default:
                return null;
        }
    }

    private JSONArray loadOrInitQuestDecks(JSONArray cardList) throws Exception {
        Map<Integer, String> saved = new HashMap<>();
        try (Cursor c = store.save().rawQuery(
            "SELECT deck_index, data_json FROM decks WHERE deck_kind='quest' ORDER BY deck_index", null)) {
            while (c.moveToNext()) saved.put(c.getInt(0), c.getString(1));
        }

        // Build default 6-member starter deck (103/104/105 gen members)
        int[] defaultChars = new int[]{1031, 1021, 1032, 1022, 1033, 1023};
        List<String> starter = new ArrayList<>();
        for (int ch : defaultChars) {
            for (int i = cardList.length() - 1; i >= 0; i--) {
                JSONObject c = cardList.getJSONObject(i);
                if (c.optInt("character_id") == ch) {
                    starter.add(c.getString("d_card_datas_id"));
                    break;
                }
            }
        }
        for (int i = 0; i < cardList.length() && starter.size() < 6; i++) {
            String did = cardList.getJSONObject(i).getString("d_card_datas_id");
            if (!starter.contains(did)) starter.add(did);
        }

        JSONArray out = new JSONArray();
        for (int d = 1; d <= 10; d++) {
            if (saved.containsKey(d)) {
                out.put(new JSONObject(saved.get(d)));
            } else {
                JSONObject deck = new JSONObject();
                deck.put("d_deck_datas_id", String.format("00000000-0000-4000-c000-%012d", d));
                deck.put("deck_name", "編成" + d);
                deck.put("deck_no", (long) d);
                deck.put("generations_id", 103);
                deck.put("ace_card", starter.isEmpty() ? "" : starter.get(0));
                JSONArray dc = new JSONArray();
                if (d == 1) {
                    for (int s = 0; s < starter.size(); s++) {
                        JSONObject slot = new JSONObject();
                        slot.put("d_deck_cards_id", String.format("00000000-0000-4000-c%03d-%012d", d, s + 1));
                        slot.put("d_card_datas_id", starter.get(s));
                        slot.put("grade_card_bonus_value", 0);
                        slot.put("grade_card_bonus_limit_up", 0);
                        slot.put("slot_no", (long) (s + 1));
                        slot.put("side_style1_d_card_datas_id", "");
                        slot.put("side_style1_grade_card_bonus_value", 0);
                        slot.put("side_style1_grade_card_bonus_limit_up", 0);
                        slot.put("side_style2_d_card_datas_id", "");
                        slot.put("side_style2_grade_card_bonus_value", 0);
                        slot.put("side_style2_grade_card_bonus_limit_up", 0);
                        dc.put(slot);
                    }
                }
                deck.put("deck_cards_list", dc);
                deck.put("is_change_deck_cards", false);
                deck.put("grade_bonus_value", 0);
                if (d == 1) saveQuestDeck(deck);
                out.put(deck);
            }
        }
        return out;
    }

    private void saveQuestDeck(JSONObject deck) {
        int dno = (int) deck.optLong("deck_no", 1);
        String name = deck.optString("deck_name", "編成" + dno);
        synchronized (store) {
            store.save().execSQL(
                "INSERT OR REPLACE INTO decks(deck_kind, deck_index, name, data_json) VALUES('quest', ?, ?, ?)",
                new Object[]{dno, name, deck.toString()}
            );
        }
    }

    private JSONObject getDeckByIdOrNo(String deckId, int deckNo) throws Exception {
        JSONArray cards = new JSONObject(m1.getOrBuildCardListJson()).getJSONArray("user_card_data_list");
        JSONArray decks = loadOrInitQuestDecks(cards);
        if (deckId != null && !deckId.isEmpty()) {
            for (int i = 0; i < decks.length(); i++) {
                JSONObject d = decks.getJSONObject(i);
                if (deckId.equals(d.optString("d_deck_datas_id"))) return d;
            }
        }
        for (int i = 0; i < decks.length(); i++) {
            JSONObject d = decks.getJSONObject(i);
            if (d.optInt("deck_no") == deckNo) return d;
        }
        return decks.getJSONObject(0);
    }

    private int resolveStageMusicId(int stageId, int fallback) {
        SQLiteDatabase mdb = store.master();
        if (mdb == null || stageId <= 0) return fallback;
        String[] tables = new String[]{
            "StandardQuestStages", "DreamQuestStages", "DailyQuestStages",
            "GradeQuestStages", "MusicLearningQuestStages"
        };
        for (String t : tables) {
            try (Cursor c = mdb.rawQuery(
                "SELECT QuestMusicsDetail FROM \"" + t + "\" WHERE Id=?",
                new String[]{String.valueOf(stageId)})) {
                if (c.moveToFirst()) {
                    int m = c.getInt(0);
                    if (m > 0) return m;
                }
            } catch (Exception ignored) {}
        }
        return fallback;
    }

    // ==================== OUT QUEST LIVE ====================

    private JSONObject handleOutQuestLive(String path, JSONObject req) throws Exception {
        switch (path) {
            case "/v1/out_quest_live/get_quest_top":
                return handleGetQuestTop();
            case "/v1/out_quest_live/get_quest_list":
                return handleGetQuestList();
            case "/v1/out_quest_live/get_live_setting":
                return handleGetLiveSetting(req);
            case "/v1/out_quest_live/set_live_setting":
                return handleSetLiveSetting(req);
            case "/v1/out_quest_live/get_quest_clear_status_list":
                return M1ApiHandler.obj("quest_clear_status_list", new JSONArray());
            case "/v1/out_quest_live/get_stamina_recovery_info":
                return M1ApiHandler.obj("user_stamina", buildUserStamina(), "stamina_recovery_item_list", new JSONArray());
            case "/v1/out_quest_live/recovery_stamina":
                return M1ApiHandler.obj("user_stamina", buildUserStamina());
            case "/v1/out_quest_live/get_play_report":
                return M1ApiHandler.obj("play_report", "");

            // Standard (60 areas, 900 stages)
            case "/v1/out_quest_live/standard/get_area_select":
                return buildStandardAreaSelect();
            case "/v1/out_quest_live/standard/get_stage_select":
                return handleStandardStageSelect(req);
            case "/v1/out_quest_live/standard/get_stage_data":
                return handleStandardStageData(req);
            case "/v1/out_quest_live/standard/set_area_select_view_hist":
                return new JSONObject();

            // Dream (26 series, 130 stages)
            case "/v1/out_quest_live/dream/get_member_select":
                return M1ApiHandler.obj("quest_lives", buildDreamLiveList());
            case "/v1/out_quest_live/dream/set_card":
            case "/v1/out_quest_live/dream/notify_member_release_confirm":
                return M1ApiHandler.obj("result", true);

            // Daily (5 series, 25 stages)
            case "/v1/out_quest_live/daily/get_stage_select":
                return M1ApiHandler.obj(
                    "user_daily_ticket_info", M1ApiHandler.obj("ticket_num", 99, "max_ticket_num", 99, "next_recovery_time", ConfigStore.ENDLESS_DATE_ISO),
                    "temporary_release_daily_quest_series_id_list", new JSONArray()
                );
            case "/v1/out_quest_live/daily/get_stage_list":
                return handleDailyStageList(req);
            case "/v1/out_quest_live/daily/get_stage_data":
                return handleDailyStageData(req);
            case "/v1/out_quest_live/daily/get_release_ticket":
            case "/v1/out_quest_live/daily/set_release":
            case "/v1/out_quest_live/daily/get_recovery_challenge_count":
            case "/v1/out_quest_live/daily/recovery_challenge_count":
                return M1ApiHandler.obj("result", true, "challenge_count", 99);

            // Music Learning (236 musics, 1888 stages)
            case "/v1/out_quest_live/music_learning/get_music_select":
                return handleMusicLearningSelect();
            case "/v1/out_quest_live/music_learning/set_music":
                return M1ApiHandler.obj("result", true);

            // Grade & GradeChallenge (15 seasons, 75 series, 289 stages)
            case "/v1/out_quest_live/grade/get_quest_list":
                return handleGradeGetQuestList();
            case "/v1/out_quest_live/grade/get_live_list":
                return handleGradeGetLiveList();
            case "/v1/out_quest_live/grade/get_stage_list":
                return handleGradeGetStageList(req);
            case "/v1/out_quest_live/grade/get_stage_data":
                return handleGradeGetStageData(req);
            case "/v1/out_quest_live/grade/set_quest_start":
                return handleGradeSetQuestStart(req);
            case "/v1/out_quest_live/grade/set_quest_action":
                return M1ApiHandler.obj("action_point", 15, "square_type", 2, "add_skill_id_list", new JSONArray());
            case "/v1/out_quest_live/grade/set_quest_add_skill":
                return M1ApiHandler.obj("action_point", 15);
            case "/v1/out_quest_live/grade/set_quest_retire":
                return M1ApiHandler.obj(
                    "clear_grade_quest_rewards_id_list", new JSONArray(),
                    "live_point", 1000L,
                    "reward_list", new JSONArray(),
                    "grade_up_data", JSONObject.NULL
                );
            case "/v1/out_quest_live/grade/set_reward":
                return M1ApiHandler.obj("grade_rewards", new JSONArray());
            case "/v1/out_quest_live/grade/get_rank_list":
            case "/v1/out_quest_live/grade/get_ranking_list":
            case "/v1/out_quest_live/grade_challenge/get_quest_list":
            case "/v1/out_quest_live/grade_challenge/get_ranking_list":
                return M1ApiHandler.obj("stage_list", new JSONArray(), "ranking_list", new JSONArray(), "is_update_grade_live", false);

            // Grand Prix (schema-exact offline responses)
            case "/v1/out_quest_live/grand_prix/get_top_info":
                return M1ApiHandler.obj(
                    "start_date", "2026-01-01T00:00:00Z",
                    "end_date", "2026-06-30T23:59:59Z",
                    "grand_prix_type", 1,
                    "status", 4,
                    "search_guild_key", "",
                    "guild_name", "",
                    "guild_total_point", 0L,
                    "guild_ranking", 0,
                    "within_guild_ranking", 0,
                    "personal_total_point", 0L,
                    "personal_ranking", 0,
                    "get_points", new JSONArray(),
                    "personal_rewards", new JSONArray(),
                    "circle_rewards", new JSONArray()
                );
            case "/v1/out_quest_live/grand_prix/get_stage_select":
                return M1ApiHandler.obj(
                    "daily_total_point", 0L,
                    "best_point", 0L,
                    "stages", new JSONArray(),
                    "stage_ranking_info_list", new JSONArray(),
                    "predicated_ranking_score_info", M1ApiHandler.obj("ranking_score", 0L, "contents_type", 1)
                );
            case "/v1/out_quest_live/grand_prix/get_stage_list":
                return M1ApiHandler.obj("stage_list", new JSONArray());
            case "/v1/out_quest_live/grand_prix/get_stage_data":
                return M1ApiHandler.obj(
                    "stage_name", "",
                    "clear_status", 3L,
                    "stage_reward_list", new JSONArray(),
                    "playable_count", 0,
                    "play_count", 0,
                    "play_count_bonus_value", 0,
                    "skip_guarantee_point", 0L,
                    "music_list", buildAllStageMusics(),
                    "is_today_playable", false
                );
            case "/v1/out_quest_live/grand_prix/get_history":
                return M1ApiHandler.obj("get_point_histories", new JSONArray());
            case "/v1/out_quest_live/grand_prix/get_ranking_list":
                return M1ApiHandler.obj(
                    "status", 4,
                    "my_rank", 0,
                    "lowest_rank", 0,
                    "point_rankings", new JSONArray(),
                    "circle_high_score_rankings", new JSONArray()
                );
            case "/v1/out_quest_live/grand_prix/set_reward":
                return M1ApiHandler.obj("personal_rewards", new JSONArray(), "circle_rewards", new JSONArray());

            // Raid Event (schema-exact offline responses)
            case "/v1/out_quest_live/raid_event/get_top_info":
                return M1ApiHandler.obj(
                    "status", 4,
                    "raid_stamina", M1ApiHandler.obj("stamina_now", 5, "stamina_recovered_time", ConfigStore.ENDLESS_DATE_ISO),
                    "total_point", 0L,
                    "personal_total_point", 0L,
                    "is_not received_point_reward", false,
                    "stages", new JSONArray(),
                    "point_rewards", new JSONArray(),
                    "personal_point_rewards", new JSONArray(),
                    "piece_raid_quest_drop_rate_up_id", 0,
                    "charm_raid_quest_drop_rate_up_id", 0,
                    "is_join", false,
                    "join_message", "",
                    "stage_point_rewards", new JSONArray(),
                    "personal_stage_point_rewards", new JSONArray()
                );
            case "/v1/out_quest_live/raid_event/get_stage_list":
                return M1ApiHandler.obj("stage_list", new JSONArray());
            case "/v1/out_quest_live/raid_event/get_stage_data":
                return M1ApiHandler.obj(
                    "is_skip", false,
                    "clear_status", 3L,
                    "best_love_music_id", 103101,
                    "stage_reward_list", new JSONArray(),
                    "raid_stamina", M1ApiHandler.obj("stamina_now", 5, "stamina_recovered_time", ConfigStore.ENDLESS_DATE_ISO),
                    "music_list", buildAllStageMusics()
                );
            case "/v1/out_quest_live/raid_event/get_stamina_recovery_info":
            case "/v1/out_quest_live/raid_event/recovery_stamina":
                return M1ApiHandler.obj(
                    "raid_stamina", M1ApiHandler.obj("stamina_now", 5, "stamina_recovered_time", ConfigStore.ENDLESS_DATE_ISO),
                    "jewel_st_recovery_count", 0
                );
            case "/v1/out_quest_live/raid_event/get_dream":
                return M1ApiHandler.obj("dream", new JSONArray());
            case "/v1/out_quest_live/raid_event/set_reward":
                return M1ApiHandler.obj("point_rewards", new JSONArray(), "stage_point_rewards", new JSONArray());

            // Results
            case "/v1/out_quest_live/get_result":
            case "/v1/out_quest_live/dream/get_result":
            case "/v1/out_quest_live/music_learning/get_result":
            case "/v1/out_quest_live/grade/get_result":
            case "/v1/out_quest_live/grade_challenge/get_result":
            case "/v1/out_quest_live/grand_prix/get_result":
            case "/v1/out_quest_live/raid_event/get_result":
                return handleGetResult();

            default:
                return null;
        }
    }

    private JSONObject handleBoxEvent(String path, JSONObject req) throws Exception {
        switch (path) {
            case "/v1/box_event/get_top_info":
                return M1ApiHandler.obj(
                    "additional_box_progress_point", 0,
                    "special_reward_progress_point", 0,
                    "now_drop_box_count", 0,
                    "received_special_reward_ids", new JSONArray(),
                    "limit_reward_received_count", new JSONArray()
                );
            case "/v1/box_event/set_drop_box":
                return M1ApiHandler.obj(
                    "additional_box_progress_point", 0,
                    "special_reward_progress_point", 0,
                    "now_drop_box_count", 0,
                    "received_box_item_datas", new JSONArray()
                );
            case "/v1/box_event/set_special_reward":
                return M1ApiHandler.obj("received_special_reward_ids", new JSONArray());
            default:
                return null;
        }
    }

    private JSONObject handleGetQuestTop() throws Exception {
        JSONObject res = new JSONObject();
        res.put("standard_live_status", 1);
        res.put("daily_live_status", 1);
        res.put("music_live_status", 1);
        res.put("grade_live_status", 1);
        res.put("grade_challenge_status", 1);
        res.put("dream_live_status", 1);
        res.put("grand_prix_open", false);
        res.put("grand_prix_status", 0);
        res.put("grand_prix_id", 0);
        res.put("grand_prix_start_datetime", JSONObject.NULL);
        res.put("grand_prix_end_datetime", JSONObject.NULL);
        res.put("raid_event_status", 0);
        res.put("raid_event_id", 0);
        res.put("raid_event_start_datetime", JSONObject.NULL);
        res.put("raid_event_end_datetime", JSONObject.NULL);
        res.put("standard_area_select", buildStandardAreaSelect());
        res.put("dream_live_member_select", buildDreamLiveList());
        res.put("grade_detail", buildGradeDetail());
        res.put("open_campaign_id_list", new JSONArray());
        res.put("grade_challenge_season_id", 0);
        res.put("grade_challenge_season_start_datetime", JSONObject.NULL);
        res.put("grade_challenge_season_end_datetime", JSONObject.NULL);
        return res;
    }

    private JSONObject handleGetQuestList() throws Exception {
        JSONObject res = new JSONObject();
        res.put("standard_live_status", 1);
        res.put("daily_live_status", 1);
        res.put("music_live_status", 1);
        res.put("grade_live_status", 1);
        res.put("dream_live_status", 1);
        res.put("grand_prix_status", 0);
        res.put("grand_prix_id", 0);
        res.put("grand_prix_start_datetime", JSONObject.NULL);
        res.put("grand_prix_end_datetime", JSONObject.NULL);
        res.put("raid_event_status", 0);
        res.put("raid_event_id", 0);
        res.put("raid_event_start_datetime", JSONObject.NULL);
        res.put("raid_event_end_datetime", JSONObject.NULL);
        res.put("user_stamina", buildUserStamina());
        res.put("open_campaign_id_list", new JSONArray());
        return res;
    }

    private JSONObject buildStandardAreaSelect() throws Exception {
        JSONArray areas = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM StandardQuestAreas ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    areas.put(M1ApiHandler.obj("area_id", c.getInt(0), "is_lock", false));
                }
            }
        }
        return M1ApiHandler.obj("name", "スタンダード", "area_list", areas, "user_stamina", buildUserStamina());
    }

    private JSONObject handleStandardStageSelect(JSONObject req) throws Exception {
        int areaId = req.optInt("area_id", 1030101);
        JSONArray stages = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT Id FROM StandardQuestStages WHERE StandardQuestAreasId=? ORDER BY Id",
                new String[]{String.valueOf(areaId)})) {
                while (c.moveToNext()) {
                    int sid = c.getInt(0);
                    stages.put(M1ApiHandler.obj("stage_id", sid, "clear_status", 3L, "is_lock", false));
                }
            }
        }
        return M1ApiHandler.obj("stage_list", stages, "user_stamina", buildUserStamina(), "is_update_grade_live", false);
    }

    private JSONObject handleStandardStageData(JSONObject req) throws Exception {
        int areaId = req.optInt("area_id", 1030101);
        int stageId = req.optInt("stage_id", 0);
        JSONArray details = new JSONArray();
        int firstStage = stageId;
        int defaultMusic = 103102;
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT Id, QuestMusicsDetail FROM StandardQuestStages WHERE StandardQuestAreasId=? ORDER BY Id",
                new String[]{String.valueOf(areaId)})) {
                while (c.moveToNext()) {
                    int sid = c.getInt(0);
                    int mid = c.getInt(1);
                    if (firstStage == 0) firstStage = sid;
                    if (sid == firstStage && mid > 0) defaultMusic = mid;
                    JSONObject sd = new JSONObject();
                    sd.put("stage_id", sid);
                    sd.put("is_challenge", false);
                    sd.put("is_skip", true);
                    sd.put("clear_status", 3L);
                    sd.put("best_love_music_id", mid > 0 ? mid : defaultMusic);
                    sd.put("stage_reward_list", new JSONArray());
                    sd.put("stage_challenge_reward_list", new JSONArray());
                    details.put(sd);
                }
            }
        }
        return M1ApiHandler.obj(
            "view_stage_id", firstStage,
            "stage_detail_list", details,
            "user_stamina", buildUserStamina(),
            "music_list", buildAllStageMusics()
        );
    }

    private JSONObject buildGradeDetail() throws Exception {
        JSONObject gd = new JSONObject();
        boolean maxed = config != null && config.maxAllLevels;
        gd.put("grade_num", maxed ? SaveStore.MAX_STAGE_GRADE_NUM : 1);
        gd.put("season_grade_id", 1005013);
        gd.put("season_grade_point", maxed ? 2114000L : 0L);
        gd.put("total_grade_point", maxed ? 2114000L : 0L);
        gd.put("season_grade_point_rank", 1);
        gd.put("is_not_received_grade_reward", false);
        gd.put("grade_rewards", new JSONArray());
        gd.put("status", 4); // SeasonGradeStatusEnd
        return gd;
    }

    private JSONArray buildDreamLiveList() throws Exception {
        JSONArray arr = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            JSONArray musics = buildAllStageMusics();
            try (Cursor c = mdb.rawQuery(
                "SELECT s.Id, s.DreamLiveSeriesListId, " +
                "(SELECT MIN(st.Id) FROM DreamQuestStages st WHERE st.DreamQuestSeriesId = s.Id) " +
                "FROM DreamQuestSeries s ORDER BY s.OrderId, s.Id", null)) {
                while (c.moveToNext()) {
                    int seriesId = c.getInt(0);
                    int dreamLiveSeriesId = c.getInt(1);
                    int firstStageId = c.getInt(2);
                    JSONObject item = new JSONObject();
                    item.put("dream_quest_series_id", seriesId);
                    item.put("dream_quest_stages_id", firstStageId);
                    item.put("clear_times", 0L);
                    item.put("is_clear", false);
                    item.put("is_get_card", true);
                    item.put("limit_break_times", 0L);
                    item.put("condition_list", new JSONArray());
                    item.put("music_list", musics);
                    item.put("dream_live_series_id", dreamLiveSeriesId);
                    arr.put(item);
                }
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private JSONObject handleDailyStageList(JSONObject req) throws Exception {
        int seriesId = req.optInt("daily_quest_series_id", 3030101);
        JSONArray stages = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT Id FROM DailyQuestStages WHERE DailyQuestSeriesId=? ORDER BY Id",
                new String[]{String.valueOf(seriesId)})) {
                while (c.moveToNext()) {
                    stages.put(M1ApiHandler.obj("stage_id", c.getInt(0), "clear_status", 3L, "is_lock", false));
                }
            }
        }
        return M1ApiHandler.obj("stage_list", stages, "user_stamina", buildUserStamina());
    }

    private JSONObject handleDailyStageData(JSONObject req) throws Exception {
        int stageId = req.optInt("stage_id", 303010101);
        return M1ApiHandler.obj(
            "stage_id", stageId,
            "clear_status", 3L,
            "best_love_music_id", 103101,
            "user_daily_ticket_info", M1ApiHandler.obj("ticket_num", 99, "max_ticket_num", 99, "next_recovery_time", ConfigStore.ENDLESS_DATE_ISO),
            "stage_reward_list", new JSONArray(),
            "music_list", buildAllStageMusics()
        );
    }

    private JSONObject handleMusicLearningSelect() throws Exception {
        JSONArray mlist = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id, MusicsId FROM MusicLearningQuestSeries ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    int sid = c.getInt(0);
                    int mid = c.getInt(1);
                    JSONArray stages = new JSONArray();
                    try (Cursor sc = mdb.rawQuery(
                        "SELECT Id FROM MusicLearningQuestStages WHERE LearningLiveSeriesId=? ORDER BY Id",
                        new String[]{String.valueOf(sid)})) {
                        while (sc.moveToNext()) {
                            stages.put(M1ApiHandler.obj("stage_id", sc.getInt(0), "clear_status", 3L, "is_lock", false));
                        }
                    }
                    mlist.put(M1ApiHandler.obj(
                        "music_id", mid,
                        "mastery_level", (long) store.getEffectiveMusicMasteryLevel(config),
                        "mastery_experience", 250300L,
                        "is_owned", true,
                        "stage_list", stages
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj(
            "music_list", mlist,
            "music_point", 99999L,
            "latest_music_id", 103101,
            "character_bonus_list", new JSONArray()
        );
    }

    private JSONObject handleGetLiveSetting(JSONObject req) throws Exception {
        long qType = req.optLong("quest_live_type", 1L);
        int stageId = req.optInt("stage_id", activeStageId);
        activeQuestType = (int) qType;
        activeStageId = stageId;
        int bestMusicId = resolveStageMusicId(stageId, activeMusicId);
        activeMusicId = bestMusicId;

        JSONArray cards = new JSONObject(m1.getOrBuildCardListJson()).getJSONArray("user_card_data_list");
        JSONArray decks = loadOrInitQuestDecks(cards);
        JSONObject bestDeck = decks.length() > 0 ? decks.getJSONObject(0) : new JSONObject();

        JSONObject res = new JSONObject();
        res.put("quest_live_type", qType);
        res.put("stage_id", stageId);
        res.put("deck_data", decks);
        res.put("best_love_deck", bestDeck);
        res.put("best_love_musics_id", bestMusicId);
        res.put("user_stamina", buildUserStamina());
        res.put("music_list", buildAllStageMusics());
        res.put("user_card_data_list", cards);
        res.put("rental_deck_data", new JSONArray());
        res.put("rental_card_data_list", new JSONArray());
        res.put("friend_card_list", RhythmGameHandler.buildNpcFriendCards(cards));
        return res;
    }

    private JSONObject handleSetLiveSetting(JSONObject req) throws Exception {
        activeQuestLiveId = UUID.randomUUID().toString();
        if (req.has("quest_live_type")) activeQuestType = (int) req.optLong("quest_live_type", activeQuestType);
        if (req.has("stage_id") && req.optInt("stage_id", 0) > 0) activeStageId = req.optInt("stage_id");
        int reqMusic = req.optInt("music_id", 0);
        if (reqMusic > 0) {
            activeMusicId = reqMusic;
        } else {
            activeMusicId = resolveStageMusicId(activeStageId, activeMusicId);
        }
        JSONObject deckData = req.optJSONObject("deck_data");
        if (deckData != null && deckData.optJSONArray("deck_cards_list") != null
            && deckData.optJSONArray("deck_cards_list").length() > 0) {
            saveQuestDeck(deckData);
        } else {
            deckData = getDeckByIdOrNo(req.optString("deck_id", ""), activeDeckNo);
        }
        return buildLiveInfoResponse(deckData, req.optBoolean("is_challenge_mode", false));
    }

    private JSONObject handleGradeGetQuestList() throws Exception {
        JSONArray seasons = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor sc = mdb.rawQuery("SELECT Id FROM GradeQuestSeason ORDER BY OrderId, Id", null)) {
                while (sc.moveToNext()) {
                    int seasonId = sc.getInt(0);
                    JSONArray seriesList = new JSONArray();
                    try (Cursor rc = mdb.rawQuery(
                        "SELECT Id FROM GradeQuestSeries WHERE GradeQuestSeasonId=? ORDER BY OrderId, Id",
                        new String[]{String.valueOf(seasonId)})) {
                        while (rc.moveToNext()) {
                            seriesList.put(M1ApiHandler.obj(
                                "grade_quest_series_id", rc.getInt(0),
                                "play_status", 1,
                                "is_lock", false,
                                "clear_status", 1,
                                "reward_list", new JSONArray()
                            ));
                        }
                    }
                    seasons.put(M1ApiHandler.obj(
                        "grade_quest_season_id", seasonId,
                        "play_status", 1,
                        "is_lock", false,
                        "clear_num", seriesList.length(),
                        "quest_series_list", seriesList
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj(
            "quest_season_list", seasons,
            "point_bonus_list", new JSONArray(),
            "is_update_grade_live", false
        );
    }

    private JSONObject handleGradeGetLiveList() throws Exception {
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM GradeQuestSeries ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    list.put(M1ApiHandler.obj(
                        "quest_id", String.valueOf(c.getInt(0)),
                        "current_rank", 1L,
                        "is_lock", false,
                        "is_try", false,
                        "is_complete", false
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("grade_live_list", list);
    }

    private JSONObject handleGradeGetStageList(JSONObject req) throws Exception {
        JSONArray normals = new JSONArray();
        String bossId = "1";
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM GradeQuestStages ORDER BY Id LIMIT 10", null)) {
                while (c.moveToNext()) {
                    String sid = String.valueOf(c.getInt(0));
                    bossId = sid;
                    normals.put(M1ApiHandler.obj("stage_id", sid, "clear_status", 3, "is_lock", false));
                }
            } catch (Exception ignored) {}
        }
        JSONObject boss = M1ApiHandler.obj("stage_id", bossId, "is_lock", false, "star_num", 3L, "stage_reward_list", new JSONArray());
        return M1ApiHandler.obj("normal_stage_list", normals, "boss_stage", boss);
    }

    private JSONObject handleGradeGetStageData(JSONObject req) throws Exception {
        int sqId = req.optInt("grade_quest_square_id", 0);
        long livePt = 1000L;
        SQLiteDatabase mdb = store.master();
        if (mdb != null && sqId > 0) {
            try (Cursor c = mdb.rawQuery(
                "SELECT s.LivePoint FROM GradeQuestStages s JOIN GradeQuestSquareDatas d ON d.TargetId=s.Id WHERE d.Id=?",
                new String[]{String.valueOf(sqId)})) {
                if (c.moveToFirst()) livePt = c.getLong(0);
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("live_point", livePt, "music_list", buildAllStageMusics());
    }

    private JSONObject handleGradeSetQuestStart(JSONObject req) throws Exception {
        int seriesId = req.optInt("grade_quest_series_id", 10311);
        int charId = req.optInt("character_id", 1031);
        int startSq = 0;
        JSONArray squares = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT q.SquareId, d.SquareType FROM GradeQuestSquare q LEFT JOIN GradeQuestSquareDatas d ON d.Id=q.SquareId WHERE q.GradeQuestSeriesId=? ORDER BY q.SquareId",
                new String[]{String.valueOf(seriesId)})) {
                while (c.moveToNext()) {
                    int sqId = c.getInt(0);
                    if (startSq == 0) startSq = sqId;
                    squares.put(M1ApiHandler.obj(
                        "grade_quest_square_id", sqId,
                        "square_status", sqId == startSq ? 2 : 1
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj(
            "character_id", charId,
            "current_square_id", startSq,
            "action_point", 15,
            "quest_square_list", squares,
            "active_add_skill_id_list", new JSONArray(),
            "lot_add_skill_id_list", new JSONArray(),
            "reward_list", new JSONArray(),
            "point_bonus_list", new JSONArray()
        );
    }

    // ==================== IN QUEST LIVE ====================

    private JSONObject handleInQuestLive(String path, JSONObject req) throws Exception {
        switch (path) {
            case "/v1/in_quest_live/get_live_info": {
                if (req.has("quest_live_id") && !req.optString("quest_live_id").isEmpty()) {
                    activeQuestLiveId = req.optString("quest_live_id");
                }
                if (activeQuestLiveId.isEmpty()) activeQuestLiveId = UUID.randomUUID().toString();
                if (req.has("quest_live_type")) activeQuestType = req.optInt("quest_live_type", activeQuestType);
                if (req.has("quest_id") && req.optInt("quest_id", 0) > 0) activeStageId = req.optInt("quest_id");
                if (req.has("stage_id") && req.optInt("stage_id", 0) > 0) activeStageId = req.optInt("stage_id");
                if (req.has("music_id") && req.optInt("music_id", 0) > 0) activeMusicId = req.optInt("music_id");
                if (req.has("deck_no")) activeDeckNo = req.optInt("deck_no", 1);
                JSONObject deck = getDeckByIdOrNo(req.optString("deck_id", ""), activeDeckNo);
                return buildLiveInfoResponse(deck, req.optBoolean("is_challenge_mode", false));
            }
            case "/v1/in_quest_live/set_start":
                if (req.has("quest_live_id") && !req.optString("quest_live_id").isEmpty()) {
                    activeQuestLiveId = req.optString("quest_live_id");
                }
                return M1ApiHandler.obj("quest_start_time", config.getEffectiveServerDateIso());
            case "/v1/in_quest_live/set_finish": {
                long sc = req.optLong("score", 0L);
                if (sc == 0L && req.has("score2")) {
                    try { sc = Long.parseLong(req.optString("score2", "0")); } catch (Exception ignored) {}
                }
                prevBestScore = getStageHighScore(activeStageId);
                lastScore = sc;
                synchronized (store) {
                    store.save().execSQL(
                        "INSERT INTO quest_clears(stage_type, stage_id, high_score, stars) VALUES(?, ?, ?, 3) " +
                        "ON CONFLICT(stage_type, stage_id) DO UPDATE SET high_score = MAX(high_score, excluded.high_score), stars = 3",
                        new Object[]{String.valueOf(activeQuestType), activeStageId, sc}
                    );
                }
                return M1ApiHandler.obj(
                    "quest_live_type", (long) activeQuestType,
                    "quest_result", true,
                    "return_resource", 0L,
                    "applied_campaign_types", new JSONArray()
                );
            }
            case "/v1/in_quest_live/set_retire":
                return M1ApiHandler.obj("quest_live_type", (long) activeQuestType, "return_resource", 0L);
            case "/v1/in_quest_live/skip_quest":
                return M1ApiHandler.obj(
                    "quest_live_type", req.optLong("quest_live_type", 1L),
                    "quest_live_id", UUID.randomUUID().toString(),
                    "user_stamina", buildUserStamina(),
                    "add_style_point", 1000L,
                    "skip_reward_list", new JSONArray(),
                    "total_skip_reward_list", new JSONArray(),
                    "is_limit_over_style_point", false,
                    "mastery_level_before", (long) store.getEffectiveMusicMasteryLevel(config),
                    "mastery_level_after", (long) store.getEffectiveMusicMasteryLevel(config),
                    "mastery_level_experience", 0L,
                    "mastery_level_total_experience_before", (config != null && config.maxAllLevels) ? 250300L : 0L,
                    "before_earned_music_exp", 0L,
                    "earned_music_exp", (config != null && config.maxAllLevels) ? 0L : 100L,
                    "raid_stamina", JSONObject.NULL,
                    "add_once_event_point", 0L,
                    "event_point_reward_list", new JSONArray(),
                    "event_personal_total_point", 0L,
                    "applied_campaign_types", new JSONArray()
                );
            default:
                return null;
        }
    }

    private JSONObject buildLiveInfoResponse(JSONObject deck, boolean isChallengeMode) throws Exception {
        if (activeQuestLiveId.isEmpty()) activeQuestLiveId = UUID.randomUUID().toString();
        if (activeMusicId <= 0) activeMusicId = resolveStageMusicId(activeStageId, 103102);

        JSONArray secSkills = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT SectionNo, SectionSkillsId FROM QuestSections WHERE QuestStagesId=? ORDER BY SectionNo",
                new String[]{String.valueOf(activeStageId)})) {
                while (c.moveToNext()) {
                    secSkills.put(M1ApiHandler.obj("section_no", c.getInt(0), "section_skills_id", c.getLong(1)));
                }
            } catch (Exception ignored) {}
        }

        JSONArray fanLevels = new JSONArray();
        long memFanLv = store.getEffectiveMemberFanLevel(config);
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Characters WHERE IsExistFanLv=1 ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    fanLevels.put(M1ApiHandler.obj("character_id", c.getInt(0), "member_fan_level", memFanLv));
                }
            }
        }

        JSONObject charBonus = M1ApiHandler.obj(
            "character_id", 1031,
            "music_mastery_bonus", (config != null && config.maxAllLevels) ? 150L : 100L,
            "love_correction_value", 200L,
            "music_mastery_bonus_list", new JSONArray(),
            "season_fan_level", 10L
        );

        JSONObject res = new JSONObject();
        res.put("result", true);
        res.put("quest_live_id", activeQuestLiveId);
        res.put("quest_live_type", (long) activeQuestType);
        res.put("quest_id", activeStageId);
        res.put("is_challenge_mode", isChallengeMode);
        res.put("music_id", activeMusicId);
        res.put("deck_data", deck);
        res.put("rental_deck_data", JSONObject.NULL);
        res.put("character_bonus", charBonus);
        res.put("section_skill_list", secSkills);
        res.put("init_hand_data", "");
        res.put("grand_prix_retry_count", 0);
        res.put("grand_prix_is_rehearsal", false);
        res.put("grand_prix_id", 0);
        res.put("grade_retry_count", 0);
        res.put("grade_add_skill_list", new JSONArray());
        res.put("playable_count", 99);
        res.put("play_count", 0);
        res.put("fan_level_info_list", fanLevels);
        return res;
    }

    private JSONObject handleGetResult() throws Exception {
        long best = Math.max(prevBestScore, lastScore);
        JSONObject res = new JSONObject();
        res.put("quest_live_type", activeQuestType);
        res.put("stage_id", activeStageId);
        res.put("quest_result", true);
        res.put("result_love", lastScore);
        res.put("best_love", best);
        res.put("before_best_love", prevBestScore);
        res.put("add_style_point", 500L);
        res.put("is_challenge_mode", false);
        res.put("music_id", activeMusicId);
        res.put("reward_list", new JSONArray());
        res.put("play_report", "");
        long masteryLv = store.getEffectiveMusicMasteryLevel(config);
        res.put("mastary_level_before", masteryLv);
        res.put("mastary_level_after", masteryLv);
        res.put("mastary_level_experience", 0L);
        res.put("mastary_level_total_experience_before", (config != null && config.maxAllLevels) ? 250300L : 0L);
        res.put("first_clear_flag", prevBestScore == 0);
        res.put("first_complete_clear_flag", false);
        res.put("is_limit_over_style_point", false);
        return res;
    }

    private long getStageHighScore(int stageId) {
        try (Cursor c = store.save().rawQuery(
            "SELECT high_score FROM quest_clears WHERE stage_id=?", new String[]{String.valueOf(stageId)})) {
            if (c.moveToFirst()) return c.getLong(0);
        } catch (Exception ignored) {}
        return 0L;
    }

    private JSONArray buildAllStageMusics() throws Exception {
        JSONArray arr = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Musics ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    arr.put(M1ApiHandler.obj("m_musics_id", c.getInt(0), "is_enable", true));
                }
            }
        }
        return arr;
    }

    private JSONObject buildUserStamina() throws Exception {
        return M1ApiHandler.obj("stamina_now", 999L, "stamina_max", 999L, "stamina_recovery_time", JSONObject.NULL);
    }
}
