package com.linklike.offline;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * M1 OpenAPI JSON route handler covering:
 *   - Auth, Register, Tutorial, Push
 *   - Home, CustomSetting, Wallpaper, Clock, Announce
 *   - ActivityRecord (all 46 AdvSeries / 398 AdvDatas unlocked & persisted)
 *   - Collection & Card (all 549 maxed CardSeries, 18 Characters + StyleVoices/StyleMovies,
 *     236 Musics, 5265 Stickers, 95 Emojis, 197 Comics)
 *   - Profile, FanLevel, MyDesigns, Items, Decks
 */
public class M1ApiHandler {
    private static final String TAG = "LinkLikeAPI";
    private static final long DOTNET_EPOCH_TICKS = 621355968000000000L;

    protected final SaveStore store;
    protected final ConfigStore config;
    private final RhythmGameHandler rhythmGame;
    private final GachaHandler gacha;
    private final QuestLiveHandler questLive;
    private final MissionShopHandler missionShop;

    // Cached card list JSON payload (invalidated when display overrides or unlockAll change)
    private volatile String cachedCardListJson;
    private volatile long cachedCardListVersion = -1;
    private volatile long cardListVersion = 0;

    public M1ApiHandler(SaveStore store, ConfigStore config) {
        this.store = store;
        this.config = config;
        this.rhythmGame = new RhythmGameHandler(store, this, config);
        this.gacha = new GachaHandler(store, config);
        this.questLive = new QuestLiveHandler(store, this, config);
        this.missionShop = new MissionShopHandler(store, config);
    }

    public void invalidateCardCache() {
        cardListVersion++;
    }

    /**
     * Top-level entrypoint returning raw JSON text (object or array).
     * Supports OpenAPI endpoints whose response schema is a top-level JSON array (e.g. get_theme_list).
     */
    public String handleRaw(String path, JSONObject req) throws Exception {
        if ("/v1/webview/school_idol_connect_post/get_theme_list".equals(path)) {
            return "[]";
        }
        JSONObject obj = handle(path, req);
        return obj != null ? obj.toString() : null;
    }

    public JSONObject handle(String path, JSONObject req) throws Exception {
        if (path.startsWith("/v1/rhythm_game")) {
            JSONObject r = rhythmGame.handle(path, req);
            if (r != null) return r;
        }
        if (path.startsWith("/v1/gacha/") || path.startsWith("/v1/webview/gacha/")) {
            JSONObject r = gacha.handle(path, req);
            if (r != null) {
                if ("/v1/gacha/set_purchase".equals(path) || "/v1/gacha/set_guarantee_point_exchange".equals(path)) {
                    invalidateCardCache();
                }
                return r;
            }
        }
        if (path.startsWith("/v1/out_quest_live/") || path.startsWith("/v1/in_quest_live/")
            || path.startsWith("/v1/user/deck/") || path.startsWith("/v1/box_event/")) {
            JSONObject r = questLive.handle(path, req);
            if (r != null) return r;
        }
        if (path.startsWith("/v1/circle/")) {
            return handleCircle(path, req);
        }
        if (path.startsWith("/v1/jewel_shop/") || "/v1/webview/shop/get_membership_perk_detail".equals(path)) {
            return handleJewelShop(path, req);
        }
        if (path.startsWith("/v1/mission/") || path.startsWith("/v1/beginner_mission/")
            || path.startsWith("/v1/step_up_beginner_mission/")
            || path.startsWith("/v1/chapter/") || path.startsWith("/v1/shop/")
            || path.startsWith("/v1/sisca_store/") || path.startsWith("/v1/item_store/")
            || path.startsWith("/v1/item_exchange/") || path.startsWith("/v1/sticker_exchange/")
            || path.startsWith("/v1/petal_exchange/") || path.startsWith("/v1/gp_prize_exchange/")
            || path.startsWith("/v1/select_ticket_exchange/")) {
            JSONObject r = missionShop.handle(path, req);
            if (r != null) return r;
        }
        switch (path) {
            // --- Auth / Register / Tutorial ---
            case "/v1/user/login":
                return handleUserLogin(req);
            case "/v1/register/get_terms":
                return obj("terms_version", 1, "url", "http://127.0.0.1:" + config.serverPort + "/web/terms");
            case "/v1/register/approve_terms":
            case "/v1/register/set_approve_terms":
                return obj("is_approve", true);
            case "/v1/register/set_new_user":
                return obj("player_id", store.getPlayerId(), "device_specific_id", "00000000-0000-4000-8000-000000000001");
            case "/v1/register/set_user_data":
            case "/v1/tutorial/set_step":
            case "/v1/user/set_simple_tutorial_finish":
            case "/v1/user/set_contents_release_effect_history":
            case "/v1/user/push_device":
            case "/v1/user/push_devices":
                return new JSONObject();

            // --- Home & Announce ---
            case "/v1/home/get_home":
                return handleHomeGetHome();
            case "/v1/home/get_custom_setting":
                return handleHomeGetCustomSetting();
            case "/v1/home/get_login_bonus":
                return handleHomeGetLoginBonus();
            case "/v1/home/get_wallpaper_setting":
                return handleHomeGetWallpaperSetting();
            case "/v1/home/set_wallpaper_setting":
                return handleHomeSetWallpaperSetting(req);
            case "/v1/home/set_current_wallpaper_setting":
                return handleHomeSetCurrentWallpaper(req);
            case "/v1/home/notify_wallpaper_setting":
            case "/v1/home/set_clock_setting":
            case "/v1/home/set_show_retire":
                return new JSONObject();
            case "/v1/common/get_header_announs":
                return obj("d_header_announcements_id", "", "announce_type", 0, "text", "", "transition_scene", "", "transition_value", "");
            case "/v1/announce/list":
                return obj("announce_list", new JSONArray());
            case "/v1/announce/detail":
                return obj("title", "Link! Like! Offline", "body", "Offline Archive Mode");

            // --- Activity Record (Story ADV: all 46 series / 398 episodes) ---
            case "/v1/activity_record/get_top":
                return handleActivityRecordGetTop();
            case "/v1/activity_record/notify_month_displayed":
                return new JSONObject();
            case "/v1/activity_record/play_adv_data":
                return handleActivityRecordPlayAdvData(req);
            case "/v1/activity_record/set_watchable_status":
                return obj("watchable_status", 1, "adv_unlock_item_num", 999);

            // --- Cards ---
            case "/v1/user/card/get_list":
                return new JSONObject(getOrBuildCardListJson());
            case "/v1/user/card/get_detail":
                return handleUserCardGetDetail(req);
            case "/v1/card/get_display_data":
                return handleCardGetDisplayData(req);
            case "/v1/card/set_display_data":
                return handleCardSetDisplayData(req);

            // --- Collection (Character, Music, Sticker, Emoji, Gallery/Comic) ---
            case "/v1/collection/get_character_info":
                return handleCollectionGetCharacterInfo(req);
            case "/v1/collection/get_music_list":
                return handleCollectionGetMusicList();
            case "/v1/collection/set_music_play":
                return handleCollectionSetMusicPlay(req);
            case "/v1/collection/get_sticker_list":
                return handleCollectionGetStickerList();
            case "/v1/collection/get_emoji_list":
                return handleCollectionGetEmojiList();
            case "/v1/collection/get_gallary_list":
                return handleCollectionGetGallaryList();
            case "/v1/collection/set_gallary_data":
                return new JSONObject();

            // --- Profile & FanLevel & MyDesigns ---
            case "/v1/profile/get_info":
                return handleProfileGetInfo();
            case "/v1/profile/get_fan_level_info":
                return handleProfileGetFanLevelInfo();
            case "/v1/profile/get_fan_level_ranking":
                return handleProfileGetFanLevelRanking(req);
            case "/v1/profile/get_my_design_card_list":
                return obj("my_design_list", store.getMyDesignsJson(1));
            case "/v1/profile/get_my_design_icon_list":
                return obj("my_design_list", store.getMyDesignsJson(2));
            case "/v1/profile/get_profile_card":
                return obj("profile_card_parts_info", store.getKv("profile_card_parts_info", "\"\""));
            case "/v1/profile/get_profile_icon":
                return obj("profile_icon_parts_info", store.getKv("profile_icon_parts_info", "\"\""));
            case "/v1/profile/get_mute_list":
                return obj("mute_list", new JSONArray());
            case "/v1/profile/set_name":
                if (req.has("player_name")) store.setKv("player_name", req.optString("player_name", store.getPlayerName()));
                else if (req.has("name")) store.setKv("player_name", req.optString("name", store.getPlayerName()));
                return new JSONObject();
            case "/v1/profile/set_comment":
            case "/v1/profile/set_introduction":
                if (req.has("comment")) store.setKv("comment", req.optString("comment", ""));
                else if (req.has("introduction")) store.setKv("comment", req.optString("introduction", ""));
                return new JSONObject();
            case "/v1/profile/set_birthday":
                if (req.has("birthday")) store.setKv("birthday", req.optString("birthday", store.getBirthday()));
                return new JSONObject();
            case "/v1/profile/set_profile_card":
                if (req.has("profile_card_parts_info")) store.setKv("profile_card_parts_info", req.optString("profile_card_parts_info", "\"\""));
                return new JSONObject();
            case "/v1/profile/set_profile_icon":
                if (req.has("profile_icon_parts_info")) store.setKv("profile_icon_parts_info", req.optString("profile_icon_parts_info", "\"\""));
                return new JSONObject();
            case "/v1/profile/set_my_design_card":
            case "/v1/profile/set_my_design_icon":
            case "/v1/profile/set_my_design":
                return handleProfileSaveMyDesign(path, req);
            case "/v1/profile/delete_my_design":
                if (req.has("d_profile_my_designs_id")) store.deleteMyDesign(req.optString("d_profile_my_designs_id"));
                return new JSONObject();
            case "/v1/profile/get_my_design_icon":
                return obj("profile_icon_parts_info", store.getKv("profile_icon_parts_info", "\"\""));
            case "/v1/profile/set_my_design_name":
                return obj("result", true);
            case "/v1/profile/use_fanlevel_point_stocks":
                return obj("result", true, "fan_level", store.getEffectiveFanLevel(config));

            // --- Items ---
            case "/v1/user/items/get_list":
            case "/v1/user/item/get_list":
                return handleUserItemGetList();
            case "/v1/user/item/get_detail":
                return obj("d_item_datas_id", req.optString("d_item_datas_id", ""), "item_type", 1, "name", "", "description", "", "item_num", 9999, "quest_list", new JSONArray(), "limit_date_time", JSONObject.NULL, "transition_scene", "", "resource_file_name", "");
            case "/v1/user/jewel/get_history":
                return obj("jewel_history_list", new JSONArray());

            // --- Present Box ---
            case "/v1/present_box/get_list": {
                int page = req.optInt("page", 1);
                JSONArray pageItems = (page <= 1) ? store.getPresentItems(false) : new JSONArray();
                // Client loops pages while total_count > 0; 0 signals final page
                return obj("total_count", 0, "page", page, "items", pageItems);
            }
            case "/v1/present_box/get_history": {
                int page = req.optInt("page", 1);
                JSONArray pageItems = (page <= 1) ? store.getPresentItems(true) : new JSONArray();
                return obj("total_count", 0, "page", page, "items", pageItems);
            }
            case "/v1/present_box/item_detail": {
                JSONArray items = store.getPresentItems(false);
                String targetId = req.optString("d_present_boxes_id", "");
                JSONObject found = items.length() > 0 ? items.getJSONObject(0) : new JSONObject();
                for (int i = 0; i < items.length(); i++) {
                    if (targetId.equals(items.getJSONObject(i).optString("d_present_boxes_id"))) {
                        found = items.getJSONObject(i);
                        break;
                    }
                }
                return obj("item", found, "num", found.optInt("num", 1));
            }
            case "/v1/present_box/set_item": {
                JSONArray claimed = store.claimPresentByUuid(req.optString("d_present_boxes_id", ""));
                JSONObject successItem = claimed.length() > 0 ? claimed.getJSONObject(0) : null;
                return obj(
                    "result", 1,
                    "receipt_success_item", successItem != null ? successItem : JSONObject.NULL,
                    "receipt_failed_item", JSONObject.NULL,
                    "grade_up_data", JSONObject.NULL,
                    "is_not_received_grade_reward", false
                );
            }
            case "/v1/present_box/set_item_all": {
                JSONArray claimed = store.claimAllPresents();
                return obj(
                    "result", 1,
                    "receipt_success_items", claimed,
                    "receipt_failed_items", new JSONArray(),
                    "receipt_exclude_items", new JSONArray(),
                    "grade_up_data", JSONObject.NULL,
                    "is_not_received_grade_reward", false
                );
            }

            // --- Card Training & Progression (/v1/user/card/*) ---
            case "/v1/user/card/check_style_level_up":
                return handleCheckStyleLevelUp(req);
            case "/v1/user/card/style_level_up":
                return handleStyleLevelUp(req);
            case "/v1/user/card/check_evolution":
                return handleCheckEvolution(req);
            case "/v1/user/card/evolution":
                return handleEvolution(req);
            case "/v1/user/card/check_limit_break":
                return handleCheckLimitBreak(req);
            case "/v1/user/card/limit_break":
                return handleLimitBreak(req);
            case "/v1/user/card/check_skill_level_up":
                return handleCheckSkillLevelUp(req);
            case "/v1/user/card/skill_level_up":
                return handleSkillLevelUp(req);
            case "/v1/user/card/rhythm_game_skill_level_up":
                return handleRhythmGameSkillLevelUp(req);
            case "/v1/user/card/get_detail_rental":
                return obj("rental_card_data", JSONObject.NULL);

            // --- Follow / Friend ---
            case "/v1/follow/get_list":
                return obj("follow_info_list", new JSONArray(), "max_follow_count", 30L);
            case "/v1/follow/get_follower_list":
                return obj("follower_info_list", new JSONArray(), "max_follower_count", 30L);
            case "/v1/follow/recommend_list":
                return obj("recommend_info_list", new JSONArray(), "max_recommend_count", 30L);
            case "/v1/follow/live_chat_group_list":
                return obj("group_x", new JSONArray(), "group_y", new JSONArray());
            case "/v1/follow/search_id":
            case "/v1/follow/set_follow":
                return obj("resultCode", 1);
            case "/v1/follow/set_friend_card":
                if (req.has("school_idol_stage_card_id")) store.setKv("friend_card_stage", req.optString("school_idol_stage_card_id"));
                if (req.has("rhythm_game_card_id")) store.setKv("friend_card_rg", req.optString("rhythm_game_card_id"));
                return obj("result", true);

            case "/v1/friend/get_list":
                return obj("friend_info_list", new JSONArray(), "max_friend_count", 30L);
            case "/v1/friend/get_request_list":
                return obj(
                    "friend_request_info_data", obj("waiting_list", new JSONArray(), "requesting_list", new JSONArray()),
                    "max_friend_waiting_count", 30L,
                    "max_friend_requesting_count", 30L
                );
            case "/v1/friend/search_name":
            case "/v1/friend/search_recommend":
                return obj("friend_info_list", new JSONArray());
            case "/v1/friend/search_player_id":
                return obj("friend_info", JSONObject.NULL);
            case "/v1/friend/set_request":
            case "/v1/friend/set_approve":
            case "/v1/friend/set_reject":
            case "/v1/friend/set_cancel":
            case "/v1/friend/set_delete":
            case "/v1/friend/update_request_view_history":
                return obj("result", true);

            // --- Video Streaming / Archive / WithLive / FesLive (schema-exact offline responses) ---
            case "/v1/archive/get_home":
                return obj(
                    "favorite_channel_list", new JSONArray(),
                    "live_archive_list", new JSONArray(),
                    "trailer_archive_list", new JSONArray(),
                    "recommend_archive_list", new JSONArray(),
                    "with_station_list", new JSONArray(),
                    "music_video_list", new JSONArray()
                );
            case "/v1/archive/get_archive_list":
                return obj(
                    "archive_list", new JSONArray(),
                    "filterable_characters", new JSONArray(),
                    "sortable_fields", new JSONArray()
                );
            case "/v1/archive/get_with_station_list":
                return obj(
                    "with_station_list", new JSONArray(),
                    "filterable_characters", new JSONArray(),
                    "sortable_fields", new JSONArray()
                );
            case "/v1/archive/get_channel_list":
                return obj("channel_list", new JSONArray());
            case "/v1/archive/get_channel_movie_list":
                return obj(
                    "name", "",
                    "description", "",
                    "banner_image_url", "",
                    "icon_asset_bundle", "",
                    "icon_resource_file_name", "",
                    "is_favorite", false,
                    "live_archive_list", new JSONArray(),
                    "trailer_archive_list", new JSONArray(),
                    "archive_list", new JSONArray(),
                    "is_watched", true
                );
            case "/v1/archive/get_season_list":
                return obj("season_list", new JSONArray());
            case "/v1/archive/get_ranking_list":
                return obj(
                    "my_rank_status", 0,
                    "status", 0,
                    "ranking_start_time", JSONObject.NULL,
                    "ranking_end_time", JSONObject.NULL,
                    "my_rank", 0,
                    "cheer_point", 0L,
                    "cheer_rewards", new JSONArray(),
                    "cheer_rankings", new JSONArray()
                );
            case "/v1/archive/set_recommend_channel":
            case "/v1/archive/set_cancel_recommend_channel":
            case "/v1/archive/set_fes_camera":
            case "/v1/archive/set_purchase_ticket":
            case "/v1/archive/withlive_stars":
                return obj("result", true);
            case "/v1/archive/withlive_gift":
                return obj("user_gift_pt", 0, "total_user_gift_pt", 0);
            case "/v1/archive/withlive_info":
                return obj(
                    "timelines", new JSONArray(),
                    "polling_interval", 60,
                    "has_extra_admission", false,
                    "is_archive_published", true
                );
            case "/v1/archive/withlive_prize":
                return obj(
                    "user_gift_pt", 0,
                    "user_gift_pt_without_archive", 0,
                    "star_info", obj("star_num", 0, "member_exp_per_star", 0L),
                    "characters", new JSONArray(),
                    "season_id", 10501,
                    "season_fanlevel_point_stock", 0,
                    "season_fanlevel_point_stock_limit", 0
                );
            case "/v1/withlive/get_list":
                return obj("withlive_info", new JSONArray());
            case "/v1/feslive/get_list":
                return obj("feslive_info", new JSONArray());
            default:
                return null;
        }
    }

    private JSONObject buildEmptyCircleRankingInfo() throws Exception {
        return obj(
            "name", "",
            "rank", 0,
            "month", 0L,
            "point", 0L,
            "member_ranking_list", new JSONArray()
        );
    }

    private JSONObject buildEmptyCircleInfo() throws Exception {
        return obj(
            "search_guild_key", "",
            "guild_id", "",
            "guild_name", "",
            "leader_player_id", "",
            "guild_rank", 1,
            "guild_policy_action", 1,
            "guild_policy_recruiting", 1,
            "guild_comment", "",
            "guild_member_num", 0L,
            "guild_icon_parts_info", "\"\"",
            "d_chat_rooms_id", "",
            "feslive_rank_message", "",
            "d_guild_invitations_id", "",
            "circle_invitations_id", "",
            "circle_ranking_info", buildEmptyCircleRankingInfo(),
            "is_join_guild_ranking", false
        );
    }

    private JSONObject handleCircle(String path, JSONObject req) throws Exception {
        switch (path) {
            case "/v1/circle/get_circle_top_info":
                // Non-null CircleInfo with empty guild_id cleanly signals NoCircleData(2) without NRE
                return obj(
                    "circle_info", buildEmptyCircleInfo(),
                    "circle_member_list", new JSONArray(),
                    "circle_ranking_info", buildEmptyCircleRankingInfo(),
                    "item_request_result", obj("item_id", 0, "num", 0L),
                    "emoji_list", new JSONArray(),
                    "membership_list", new JSONArray()
                );
            case "/v1/circle/get_info":
            case "/v1/circle/set_create":
                return obj("circle_info", buildEmptyCircleInfo());
            case "/v1/circle/get_detail":
                return obj(
                    "circle_info", buildEmptyCircleInfo(),
                    "circle_member_list", new JSONArray(),
                    "circle_ranking_info", buildEmptyCircleRankingInfo()
                );
            case "/v1/circle/get_list":
                return obj("circle_info_list", new JSONArray(), "page_num", 1L, "total_page", 1L);
            case "/v1/circle/get_invite_and_join_info":
                return obj("invite_info_list", new JSONArray(), "join_info_list", new JSONArray());
            case "/v1/circle/get_invite_list":
                return obj("invitations_list", new JSONArray());
            case "/v1/circle/get_chat_log_list":
                return obj(
                    "circle_chat_log_list", new JSONArray(),
                    "commenter_info_list", new JSONArray(),
                    "polling_interval", 60L,
                    "latest_chat_order_id", 0L
                );
            case "/v1/circle/set_chat_message":
                return obj("chat_comment", req.optString("comment", ""));
            default:
                return obj("result", true);
        }
    }

    private JSONObject handleJewelShop(String path, JSONObject req) throws Exception {
        switch (path) {
            case "/v1/jewel_shop/get_list":
                return obj("bundle_id", config.packageId, "jewel_shop_item_info", new JSONArray());
            case "/v1/jewel_shop/get_membership_list":
                return obj("bundle_id", config.packageId, "membership_list", new JSONArray());
            case "/v1/jewel_shop/get_birthday":
                return obj(
                    "birthday", obj("birthday", "2000-01-01T00:00:00Z", "age", 26L, "buyable", true, "total_amounts", 0L, "balance", 999999L),
                    "has_sisca_charge_pending_receipt", false,
                    "has_item_store_pending_receipt", false
                );
            case "/v1/jewel_shop/set_birthday":
                return obj("result", true);
            case "/v1/jewel_shop/set_purchase":
            case "/v1/jewel_shop/set_membership_purchase":
                return obj(
                    "result", true,
                    "payment_items_id", 0,
                    "name", "",
                    "product_id", "",
                    "tier", 0L,
                    "paid_jewel", 999999L,
                    "free_jewel", 999999L,
                    "membership_status", 0
                );
            case "/v1/webview/shop/get_membership_perk_detail":
                return obj(
                    "name", "",
                    "description", "",
                    "start_time", "2026-01-01T00:00:00Z",
                    "end_time", ConfigStore.ENDLESS_DATE_ISO,
                    "select_ticket_serieses", new JSONArray()
                );
            default:
                return obj("result", true);
        }
    }

    private JSONObject handleUserLogin(JSONObject req) throws Exception {
        JSONArray tutorials = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Tutorials ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    JSONObject t = new JSONObject();
                    t.put("tutorial_id", c.getInt(0));
                    t.put("is_complete", true);
                    tutorials.put(t);
                }
            }
        }
        JSONObject res = new JSONObject();
        res.put("type", 2);
        res.put("session_token", "offline-local-session-token");
        res.put("is_tutorial", false);
        res.put("is_term_update", false);
        res.put("is_login_bonus_receive", !config.enableLoginBonus);
        res.put("push_device_token", "");
        res.put("sisca_product_id_list", new JSONArray());
        res.put("membership_product_id_list", new JSONArray());
        res.put("item_store_product_id_list", new JSONArray());
        res.put("tutorials_status_list", tutorials);
        return res;
    }

    private JSONObject buildProfileInfo() throws Exception {
        JSONObject p = new JSONObject();
        p.put("player_name", store.getPlayerName());
        p.put("user_type", 2);
        p.put("profile_icon_parts_info", store.getKv("profile_icon_parts_info", "\"\""));
        p.put("profile_card_parts_info", store.getKv("profile_card_parts_info", "\"\""));
        p.put("fan_level", store.getEffectiveFanLevel(config));
        p.put("birthday", store.getBirthday());
        p.put("is_birthday_changeable", true);
        p.put("entry_time", "2026-01-01T00:00:00Z");
        p.put("player_id", store.getPlayerId());
        p.put("comment", store.getComment());
        p.put("last_login_date", config.getEffectiveServerDateIso());
        p.put("search_guild_key", "");
        p.put("guild_name", "");
        p.put("sticker_num", store.countTable("Stickers"));
        p.put("card_num", countPlayableCards());
        p.put("dream_style_num", 10);
        p.put("friend_num", 0);
        p.put("friend_max_num", 30);
        int musics = store.countTable("Musics");
        p.put("music_num", musics);
        p.put("music_max_num", musics);
        int stdStages = store.countTable("StandardQuestStages");
        p.put("standard_live_clear_num", stdStages);
        p.put("standard_live_top_clear_num", stdStages);
        p.put("standard_live_max_num", stdStages);
        p.put("standard_live_star_total_num", stdStages * 3);
        p.put("grade_live_clear_num", 0);
        p.put("grade_live_series_top_clear_rank_list", new JSONArray());
        p.put("grade_live_top_clear_num", 0);
        p.put("grade_live_max_num", 0);

        JSONArray fanLevels = new JSONArray();
        int memFanLv = store.getEffectiveMemberFanLevel(config);
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Characters WHERE IsExistFanLv=1 ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    JSONObject fl = new JSONObject();
                    fl.put("character_id", c.getInt(0));
                    fl.put("d_season_fan_level", 10);
                    fl.put("member_fan_level", memFanLv);
                    fanLevels.put(fl);
                }
            }
        }
        p.put("fan_level_list", fanLevels);
        p.put("friend_card_info", buildOwnFriendCards());
        return p;
    }

    private JSONArray buildOwnFriendCards() throws Exception {
        JSONArray out = new JSONArray();
        JSONArray allCards = new JSONObject(getOrBuildCardListJson()).getJSONArray("user_card_data_list");
        if (allCards.length() == 0) return out;
        String stageId = store.getKv("friend_card_stage", "");
        String rgId = store.getKv("friend_card_rg", "");
        JSONObject stageCard = findCardByUuid(allCards, stageId);
        if (stageCard == null) stageCard = allCards.getJSONObject(0);
        JSONObject rgCard = findCardByUuid(allCards, rgId);
        if (rgCard == null) rgCard = allCards.getJSONObject(allCards.length() > 1 ? 1 : 0);

        out.put(obj("card_type", 1, "user_card_info", stageCard));
        out.put(obj("card_type", 2, "user_card_info", rgCard));
        return out;
    }

    private static JSONObject findCardByUuid(JSONArray cards, String uuid) {
        if (uuid == null || uuid.isEmpty()) return null;
        for (int i = 0; i < cards.length(); i++) {
            JSONObject c = cards.optJSONObject(i);
            if (c != null && uuid.equals(c.optString("d_card_datas_id", ""))) return c;
        }
        return null;
    }

    private JSONObject handleProfileGetFanLevelRanking(JSONObject req) throws Exception {
        long memFanLv = store.getEffectiveMemberFanLevel(config);
        JSONArray rankings = new JSONArray();
        rankings.put(obj(
            "rank", 1,
            "player_id", store.getPlayerId(),
            "player_name", store.getPlayerName(),
            "profile_icon_parts_info", store.getKv("profile_icon_parts_info", "\"\""),
            "member_fan_level", memFanLv
        ));
        return obj(
            "my_rank", 1,
            "my_member_fan_level", memFanLv,
            "rankings", rankings
        );
    }

    private JSONObject handleHomeGetHome() throws Exception {
        boolean showBadge = !config.hideRedBadges;
        JSONObject badge = new JSONObject();
        badge.put("is_not_watched_adv_from_current_season", false);
        badge.put("is_not_displayed_adv_new_part", false);
        badge.put("has_daily_ticket", showBadge);
        badge.put("has_grand_prix_playable_count", showBadge);
        badge.put("latest_news_id", "0");
        badge.put("feslive_next_start_time", JSONObject.NULL);
        badge.put("feslive_next_end_time", JSONObject.NULL);
        badge.put("withlive_next_start_time", JSONObject.NULL);
        badge.put("withlive_next_end_time", JSONObject.NULL);
        badge.put("is_not_watched_quest_live_from_current_season", false);
        badge.put("is_not_received_grade_reward", false);
        badge.put("is_update_grade_live", false);
        badge.put("is_not_read_gp_prize_exchange_new_arrival", false);
        badge.put("is_not_read_item_exchange_new_arrival", false);
        badge.put("item_exchange_new_arrival_list", new JSONArray());
        badge.put("is_available_convert_limit_break_material", false);
        badge.put("is_not_read_on_sale_select_ticket_exchange_new_arrival", false);
        badge.put("is_not_read_out_sale_select_ticket_exchange_new_arrival", false);
        badge.put("is_not_received_common_mission_reward", false);
        badge.put("is_not_read_sticker_exchange_new_arrival", false);
        badge.put("is_not_read_sisca_store_new_arrival", false);

        // Include every HelpImages & RhythmGameHelpImages Scene ID so Quick Manual popups never block navigation
        java.util.LinkedHashSet<Integer> finishedSet = new java.util.LinkedHashSet<>();
        for (int id : new int[]{100, 101, 102, 103, 104, 105, 106, 107, 108, 109, 110, 111, 112}) {
            finishedSet.add(id);
        }
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT DISTINCT Scene FROM HelpImages UNION SELECT DISTINCT Scene FROM RhythmGameHelpImages ORDER BY 1", null)) {
                while (c.moveToNext()) finishedSet.add(c.getInt(0));
            } catch (Exception ignored) {}
        }
        JSONArray finishedSimple = new JSONArray();
        for (int id : finishedSet) finishedSimple.put(id);

        JSONObject res = new JSONObject();
        res.put("plan_list", new JSONArray());
        res.put("is_login_bonus", config.enableLoginBonus);
        res.put("profile_info", buildProfileInfo());
        res.put("is_finish_tutorial", true);
        res.put("is_first_home", false);
        res.put("membership_update_confirm_list", new JSONArray());
        res.put("membership_pending_list", new JSONArray());
        res.put("quest_quit_info", JSONObject.NULL);
        res.put("finished_simple_tutorial_list", finishedSimple);
        res.put("beginner_mission_status", config.showBeginnerMission ? 1 : 2);
        res.put("is_not_watched_adv_from_current_season", false);
        res.put("has_daily_ticket", showBadge);
        res.put("has_grand_prix_playable_count", showBadge);
        res.put("latest_news_id", "0");
        res.put("highlighted_badge_info", badge);
        res.put("expired_limited_gacha_ticket_id_confirm_list", new JSONArray());
        res.put("standard_quest_areas_id", 1030101);
        res.put("standard_quest_stages_id", 103010101);
        res.put("refund_code", "");
        return res;
    }

    private JSONObject handleHomeGetLoginBonus() throws Exception {
        JSONArray normal = new JSONArray();
        JSONArray event = new JSONArray();
        if (config.enableLoginBonus) {
            SQLiteDatabase mdb = store.master();
            if (mdb != null) {
                try (Cursor c = mdb.rawQuery(
                        "SELECT Id, Name, LoginBonusRewardSeriesID FROM LoginBonuses ORDER BY Id DESC LIMIT 1", null)) {
                    if (c.moveToFirst()) {
                        int lbId = c.getInt(0);
                        String lbName = c.getString(1);
                        int seriesId = c.getInt(2);
                        JSONArray datas = new JSONArray();
                        try (Cursor rc = mdb.rawQuery(
                                "SELECT DayCount, RewardType, RewardId, RewardNum FROM LoginBonusRewardDatas " +
                                "WHERE LoginBonusRewardSeriesId=? ORDER BY DayCount LIMIT 7",
                                new String[]{String.valueOf(seriesId)})) {
                            while (rc.moveToNext()) {
                                int day = rc.getInt(0);
                                JSONArray rewards = new JSONArray();
                                rewards.put(obj(
                                    "name", "",
                                    "amount", rc.getInt(3),
                                    "reward_type", rc.getInt(1),
                                    "reward_id", rc.getInt(2)
                                ));
                                datas.put(obj(
                                    "count", day,
                                    "file_name", "",
                                    "is_get", day == 1,
                                    "is_now_get", day == 1,
                                    "rewards", rewards
                                ));
                            }
                        }
                        if (datas.length() > 0) {
                            normal.put(obj(
                                "login_bonus_id", lbId,
                                "name", lbName != null ? lbName : "",
                                "file_name", "",
                                "start_time", "2026-01-01T00:00:00Z",
                                "end_time", ConfigStore.ENDLESS_DATE_ISO,
                                "show_order", 1,
                                "datas", datas
                            ));
                        }
                    }
                }
            }
        }
        return obj("login_bonus_list", normal, "event_login_bonus_list", event);
    }

    private JSONObject handleHomeGetCustomSetting() throws Exception {
        JSONArray stickerIds = new JSONArray();
        JSONArray cardIds = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Stickers ORDER BY Priority, Id", null)) {
                while (c.moveToNext()) stickerIds.put(c.getInt(0));
            }
            for (int cid : getMaxEvoCardDataIds()) {
                cardIds.put(cid);
            }
        }
        JSONObject res = new JSONObject();
        res.put("sticker_info_list", stickerIds);
        res.put("user_card_data_list", cardIds);
        res.put("user_icon_frame", new JSONArray());
        res.put("profile_info", buildProfileInfo());
        return res;
    }

    private JSONObject handleHomeGetWallpaperSetting() throws Exception {
        JSONObject res = new JSONObject();
        res.put("current_home_wall_paper_settings_id", store.getKv("current_wallpaper_id", "offline-wp-01"));
        res.put("wall_paper_setting_list", store.getWallpapersJson());
        return res;
    }

    private JSONObject handleHomeSetWallpaperSetting(JSONObject req) throws Exception {
        String id = req.optString("d_home_wall_paper_settings_id", "offline-wp-01");
        if (id.isEmpty()) id = "offline-wp-01";
        String info = req.optString("wallpaper_setting_info", "{}");
        store.saveWallpaper(id, info);
        store.setKv("current_wallpaper_id", id);
        return obj("d_home_wall_paper_settings_id", id);
    }

    private JSONObject handleHomeSetCurrentWallpaper(JSONObject req) throws Exception {
        String id = req.optString("d_home_wall_paper_settings_id", "offline-wp-01");
        store.setKv("current_wallpaper_id", id);
        return new JSONObject();
    }

    // --- Story ADV: 46 series / 398 episodes ---
    private JSONObject handleActivityRecordGetTop() throws Exception {
        JSONArray monthlyList = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return obj("activity_record_monthly_info_list", monthlyList);

        Set<Integer> watched = store.getWatchedAdvIds();

        // Preload AdvDatas grouped by AdvSeriesId
        Map<Integer, List<JSONObject>> advBySeries = new HashMap<>();
        try (Cursor c = mdb.rawQuery(
            "SELECT Id, AdvSeriesId, Name, SubTitleName, Description, OrderId, RewardType, WatchRewardId, WatchRewardNum " +
            "FROM AdvDatas ORDER BY OrderId, Id", null)) {
            while (c.moveToNext()) {
                int id = c.getInt(0);
                int seriesId = c.getInt(1);
                JSONObject info = new JSONObject();
                info.put("adv_data_id", id);
                info.put("title", nonNull(c.getString(2)));
                info.put("order_id", c.getLong(5));
                info.put("subtitle", nonNull(c.getString(3)));
                info.put("description", nonNull(c.getString(4)));
                info.put("watchable_status", 1); // ADVWatchableStatusAble: ALL 398 unlocked
                info.put("is_not_watched", !watched.contains(id));
                info.put("open_season_fan_level", 0);
                info.put("watch_reward_list", parseWatchRewards(c.getString(6), c.getString(7), c.getString(8)));
                info.put("adv_unlock_item_num", 0);
                List<JSONObject> list = advBySeries.get(seriesId);
                if (list == null) {
                    list = new ArrayList<>();
                    advBySeries.put(seriesId, list);
                }
                list.add(info);
            }
        }

        try (Cursor c = mdb.rawQuery(
            "SELECT Id, Name, Description, StartTime, EndTime, SeasonsId FROM AdvSeries ORDER BY Id", null)) {
            while (c.moveToNext()) {
                int seriesId = c.getInt(0);
                List<JSONObject> eps = advBySeries.get(seriesId);
                JSONArray epArr = new JSONArray();
                boolean anyUnwatched = false;
                if (eps != null) {
                    for (JSONObject ep : eps) {
                        epArr.put(ep);
                        if (ep.optBoolean("is_not_watched", false)) anyUnwatched = true;
                    }
                }
                JSONObject m = new JSONObject();
                m.put("adv_series_id", seriesId);
                m.put("monthly_title", nonNull(c.getString(1)));
                m.put("monthly_description", nonNull(c.getString(2)));
                m.put("is_monthly_not_watched", !config.hideRedBadges && anyUnwatched);
                // Keep is_current_season=false so ActivityRecordModel..ctor never breaks at first unwatched 105th ep
                // and exposes all 46 series (102nd..105th Ep 1-12 + Interlude 間章 200001/200002)
                m.put("is_current_season", false);
                m.put("monthly_start_date", ticksToIso(c.getLong(3)));
                m.put("monthly_end_date", ticksToIso(c.getLong(4)));
                m.put("adv_info_list", epArr);
                m.put("is_not_displayed_new_part", false);
                monthlyList.put(m);
            }
        }

        return obj("activity_record_monthly_info_list", monthlyList);
    }

    private JSONObject handleActivityRecordPlayAdvData(JSONObject req) throws Exception {
        int advId = req.optInt("adv_data_id", 0);
        if (advId > 0) store.markAdvWatched(advId);
        return obj("watch_reward_list", new JSONArray());
    }

    private JSONArray parseWatchRewards(String typesCsv, String idsCsv, String numsCsv) throws Exception {
        JSONArray arr = new JSONArray();
        if (typesCsv == null || typesCsv.isEmpty() || idsCsv == null || numsCsv == null) return arr;
        String[] ts = typesCsv.split(",");
        String[] is = idsCsv.split(",");
        String[] ns = numsCsv.split(",");
        int n = Math.min(ts.length, Math.min(is.length, ns.length));
        for (int i = 0; i < n; i++) {
            try {
                JSONObject r = new JSONObject();
                r.put("watch_reward_type", Integer.parseInt(ts[i].trim()));
                r.put("watch_reward_id", Integer.parseInt(is[i].trim()));
                r.put("watch_reward_num", Long.parseLong(ns[i].trim()));
                arr.put(r);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    // --- Cards (all 549 maxed CardSeries) ---
    private int countPlayableCards() {
        return getMaxEvoCardDataIds().size();
    }

    private List<Integer> getMaxEvoCardDataIds() {
        List<Integer> ids = new ArrayList<>();
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return ids;
        String sql =
            "SELECT MAX(d.Id) FROM CardDatas d " +
            "INNER JOIN CardSeries s ON d.CardSeriesId = s.Id " +
            "WHERE (s.Evolution0Id > 0 OR s.Evolution1Id > 0) AND d.Name != '？？？' " +
            "GROUP BY d.CardSeriesId ORDER BY d.CardSeriesId";
        try (Cursor c = mdb.rawQuery(sql, null)) {
            while (c.moveToNext()) ids.add(c.getInt(0));
        }
        return ids;
    }

    protected synchronized String getOrBuildCardListJson() throws Exception {
        if (cachedCardListJson != null && cachedCardListVersion == cardListVersion) {
            return cachedCardListJson;
        }
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            Map<Integer, int[]> rarityMaxLvl = new HashMap<>();
            try (Cursor c = mdb.rawQuery(
                "SELECT Id, Evolution0_MaxLevel, Evolution1_MaxLevel, Evolution2_MaxLevel, Evolution3_MaxLevel, Evolution4_MaxLevel FROM CardRarities", null)) {
                while (c.moveToNext()) {
                    rarityMaxLvl.put(c.getInt(0), new int[]{c.getInt(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getInt(5)});
                }
            }
            Map<Integer, int[]> charGenSeries = new HashMap<>();
            try (Cursor c = mdb.rawQuery("SELECT Id, GenerationsId, SeriesType FROM Characters", null)) {
                while (c.moveToNext()) charGenSeries.put(c.getInt(0), new int[]{c.getInt(1), c.getInt(2)});
            }
            Map<Integer, Integer> displayOverrides = store.getCardDisplayOverrides();

            // Optional progression mode (unlockAll=false): starter 6 main-cast series + gacha pulls + per-card progress
            java.util.Set<Integer> ownedSeries = null;
            Map<Integer, int[]> progressMap = null;
            if (!config.unlockAll) {
                ownedSeries = new java.util.HashSet<>();
                for (int s : new int[]{1021501, 1022501, 1023501, 1031501, 1032501, 1033501}) {
                    ownedSeries.add(s);
                }
                try (Cursor gc = store.save().rawQuery("SELECT DISTINCT card_datas_id / 10 FROM gacha_history", null)) {
                    while (gc.moveToNext()) ownedSeries.add(gc.getInt(0));
                } catch (Exception ignored) {}
                progressMap = store.getCardProgressMap();
            }

            String sql =
                "SELECT d.Id, d.CardSeriesId, d.Name, d.CharactersId, d.Rarity, d.EvolveTimes, " +
                "d.MaxSmile, d.MaxPure, d.MaxCool, d.MaxMental, d.BeatPoint, " +
                "d.SpecialAppealSeriesId, d.SkillSeriesId, d.OrderId, d.RhythmGameSkillSeriesId, d.CenterSkillSeriesId, " +
                "s.Evolution0Id, s.Evolution1Id, s.Evolution2Id, s.Evolution3Id, s.Evolution4Id " +
                "FROM CardDatas d " +
                "INNER JOIN (SELECT CardSeriesId, MAX(Id) AS MaxId FROM CardDatas WHERE Name != '？？？' GROUP BY CardSeriesId) m " +
                "ON d.Id = m.MaxId " +
                "INNER JOIN CardSeries s ON d.CardSeriesId = s.Id " +
                "WHERE (s.Evolution0Id > 0 OR s.Evolution1Id > 0) " +
                "ORDER BY d.OrderId, d.Id";

            try (Cursor c = mdb.rawQuery(sql, null)) {
                while (c.moveToNext()) {
                    int maxCardDataId = c.getInt(0);
                    int seriesId = c.getInt(1);
                    if (ownedSeries != null && !ownedSeries.contains(seriesId)) continue;
                    String cardName = nonNull(c.getString(2));
                    int charId = c.getInt(3);
                    int rarity = c.getInt(4);
                    int maxEvo = c.getInt(5);
                    long smile = c.getLong(6);
                    long pure = c.getLong(7);
                    long cool = c.getLong(8);
                    long mental = c.getLong(9);
                    long beatPt = c.getLong(10);
                    int spAppealId = c.getInt(11);
                    int skillId = c.getInt(12);
                    long orderId = c.getLong(13);
                    int[] evoIds = new int[]{c.getInt(16), c.getInt(17), c.getInt(18), c.getInt(19), c.getInt(20)};
                    int minEvo = evoIds[0] > 0 ? 0 : 1;

                    int[] lvls = rarityMaxLvl.get(rarity);
                    int curEvo = maxEvo;
                    int cardDataId = maxCardDataId;
                    int maxLvl = (lvls != null && curEvo >= 0 && curEvo < lvls.length) ? lvls[curEvo] : 100;
                    if (maxLvl <= 0) maxLvl = 100;
                    int curLvl = maxLvl;
                    int lbTimes = 4;
                    int spSkillLv = 14;
                    int skillLv = 14;
                    int rgSkill1Lv = 14;
                    int rgSkill2Lv = 14;
                    boolean canEvolve = false;
                    boolean isEvoMax = true;
                    boolean canLimitBreak = false;
                    boolean canLevelUp = false;

                    if (progressMap != null) {
                        int[] p = progressMap.get(seriesId);
                        if (p == null) p = new int[]{minEvo, 1, 0, 1, 1, 1, 1};
                        curEvo = Math.max(minEvo, Math.min(maxEvo, p[0]));
                        if (curEvo >= 0 && curEvo < evoIds.length && evoIds[curEvo] > 0) {
                            cardDataId = evoIds[curEvo];
                        }
                        maxLvl = (lvls != null && curEvo >= 0 && curEvo < lvls.length && lvls[curEvo] > 0) ? lvls[curEvo] : 100;
                        curLvl = Math.max(1, Math.min(maxLvl, p[1]));
                        lbTimes = Math.max(0, Math.min(4, p[2]));
                        spSkillLv = Math.max(1, Math.min(14, p[3]));
                        skillLv = Math.max(1, Math.min(14, p[4]));
                        rgSkill1Lv = Math.max(1, Math.min(14, p[5]));
                        rgSkill2Lv = Math.max(1, Math.min(14, p[6]));
                        isEvoMax = (curEvo >= maxEvo);
                        canEvolve = !isEvoMax && (curLvl >= maxLvl);
                        canLimitBreak = lbTimes < 4;
                        canLevelUp = curLvl < maxLvl;
                        double scale = 0.4 + 0.6 * ((double) curLvl / Math.max(1, maxLvl));
                        smile = Math.max(100, Math.round(smile * scale));
                        pure = Math.max(100, Math.round(pure * scale));
                        cool = Math.max(100, Math.round(cool * scale));
                        mental = Math.max(50, Math.round(mental * scale));
                    }

                    int[] cg = charGenSeries.get(charId);
                    int genId = cg != null ? cg[0] : 103;
                    int seriesType = cg != null ? cg[1] : 0;

                    JSONObject card = new JSONObject();
                    card.put("d_card_datas_id", String.format("00000000-0000-4000-9000-%012d", seriesId));
                    card.put("card_datas_id", cardDataId);
                    card.put("card_name", cardName);
                    card.put("style_level", curLvl);
                    card.put("max_style_level", maxLvl);
                    card.put("limit_break_times", lbTimes);
                    card.put("max_limit_break_times", 4);

                    JSONObject params = new JSONObject();
                    params.put("smile", smile);
                    params.put("pure", pure);
                    params.put("cool", cool);
                    params.put("mental", mental);
                    params.put("beat_point", beatPt > 0 ? beatPt : 100);
                    card.put("card_parameters", params);

                    JSONArray skills = new JSONArray();
                    if (spAppealId > 0) {
                        JSONObject s1 = new JSONObject();
                        s1.put("skill_type", 1);
                        s1.put("card_skill_series_id", spAppealId);
                        s1.put("skill_level", spSkillLv);
                        s1.put("max_skill_level", 14);
                        skills.put(s1);
                    }
                    if (skillId > 0) {
                        JSONObject s2 = new JSONObject();
                        s2.put("skill_type", 2);
                        s2.put("card_skill_series_id", skillId);
                        s2.put("skill_level", skillLv);
                        s2.put("max_skill_level", 14);
                        skills.put(s2);
                    }
                    card.put("skill_list", skills);

                    card.put("character_id", charId);
                    card.put("generations_id", genId);
                    card.put("series_type", seriesType);
                    card.put("card_sort_order", orderId);

                    JSONObject bonus = new JSONObject();
                    bonus.put("character_id", charId);
                    bonus.put("music_mastery_bonus", config.maxAllLevels ? 150 : 100);
                    bonus.put("love_correction_value", 200);
                    bonus.put("music_mastery_bonus_list", new JSONArray());
                    bonus.put("season_fan_level", 10);
                    card.put("character_bonus", bonus);

                    card.put("is_evolve_possible", canEvolve);
                    card.put("is_evolve_max", isEvoMax);
                    card.put("member_fan_level", store.getEffectiveMemberFanLevel(config));
                    card.put("is_limit_break", canLimitBreak);
                    card.put("is_style_level_up", canLevelUp);

                    JSONArray rgSkills = new JSONArray();
                    for (int rt = 1; rt <= 2; rt++) {
                        JSONObject rs = new JSONObject();
                        rs.put("rhythm_game_skill_type", rt);
                        rs.put("skill_level", rt == 1 ? rgSkill1Lv : rgSkill2Lv);
                        rgSkills.put(rs);
                    }
                    card.put("rhythm_game_skill_list", rgSkills);

                    Integer disp = displayOverrides.get(seriesId);
                    card.put("display_card_id", disp != null ? disp : cardDataId);
                    card.put("parallel_card_datas_id", 0);
                    list.put(card);
                }
            }
        }
        cachedCardListJson = obj("user_card_data_list", list).toString();
        cachedCardListVersion = cardListVersion;
        return cachedCardListJson;
    }

    private JSONObject handleUserCardGetDetail(JSONObject req) throws Exception {
        String dCardId = req.optString("d_card_datas_id", "");
        int cardDatasId = req.optInt("card_datas_id", 0);
        JSONArray arr = new JSONObject(getOrBuildCardListJson()).getJSONArray("user_card_data_list");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.getJSONObject(i);
            if ((!dCardId.isEmpty() && dCardId.equals(c.optString("d_card_datas_id")))
                || (cardDatasId > 0 && c.optInt("card_datas_id") == cardDatasId)) {
                return obj("user_card_data", c);
            }
        }
        return obj("user_card_data", arr.length() > 0 ? arr.getJSONObject(0) : JSONObject.NULL);
    }

    private JSONObject handleCardGetDisplayData(JSONObject req) throws Exception {
        int seriesId = req.optInt("base_card_series_id", req.optInt("card_series_id", 0));
        Map<Integer, Integer> ov = store.getCardDisplayOverrides();
        int disp = ov.containsKey(seriesId) ? ov.get(seriesId) : lookupDefaultDisplayCardId(seriesId);
        return obj("base_card_series_id", seriesId, "display_card_id", disp);
    }

    private int lookupDefaultDisplayCardId(int seriesId) {
        SQLiteDatabase mdb = store.master();
        if (mdb != null && seriesId > 0) {
            try (Cursor c = mdb.rawQuery("SELECT MAX(Id) FROM CardDatas WHERE CardSeriesId=? AND Name != '？？？'",
                new String[]{String.valueOf(seriesId)})) {
                if (c.moveToFirst() && c.getInt(0) > 0) return c.getInt(0);
            } catch (Exception ignored) {}
        }
        return seriesId * 10;
    }

    private JSONObject handleCardSetDisplayData(JSONObject req) throws Exception {
        int seriesId = req.optInt("base_card_series_id", req.optInt("card_series_id", 0));
        int dispId = req.optInt("display_card_id", 0);
        if (seriesId > 0 && dispId > 0) {
            store.setCardDisplayOverride(seriesId, dispId);
            cardListVersion++;
        }
        return obj("base_card_series_id", seriesId, "display_card_id", dispId);
    }

    // --- Card Training / Progression Handlers (/v1/user/card/*) ---
    private int parseSeriesIdFromUuid(String dCardId) {
        if (dCardId == null || dCardId.isEmpty()) return 0;
        int dash = dCardId.lastIndexOf('-');
        try {
            return (int) Long.parseLong(dash >= 0 ? dCardId.substring(dash + 1) : dCardId);
        } catch (Exception e) {
            return 0;
        }
    }

    // Returns [minEvo, maxEvo, rarity, maxLvlEvo0..4] (length 8)
    private int[] lookupSeriesMeta(int seriesId) {
        int[] meta = new int[]{0, 4, 5, 60, 80, 100, 110, 120};
        SQLiteDatabase mdb = store.master();
        if (mdb == null || seriesId <= 0) return meta;
        try (Cursor c = mdb.rawQuery(
            "SELECT s.Evolution0Id, MAX(d.EvolveTimes), MAX(d.Rarity) FROM CardSeries s " +
            "JOIN CardDatas d ON d.CardSeriesId=s.Id WHERE s.Id=? AND d.Name != '？？？'",
            new String[]{String.valueOf(seriesId)})) {
            if (c.moveToFirst()) {
                meta[0] = c.getInt(0) > 0 ? 0 : 1;
                meta[1] = c.getInt(1);
                meta[2] = c.getInt(2);
            }
        } catch (Exception ignored) {}
        try (Cursor c = mdb.rawQuery(
            "SELECT Evolution0_MaxLevel, Evolution1_MaxLevel, Evolution2_MaxLevel, Evolution3_MaxLevel, Evolution4_MaxLevel FROM CardRarities WHERE Id=?",
            new String[]{String.valueOf(meta[2])})) {
            if (c.moveToFirst()) {
                for (int i = 0; i < 5; i++) meta[3 + i] = c.getInt(i);
            }
        } catch (Exception ignored) {}
        return meta;
    }

    private JSONObject handleCheckStyleLevelUp(JSONObject req) throws Exception {
        int sid = parseSeriesIdFromUuid(req.optString("d_card_datas_id", ""));
        int[] meta = lookupSeriesMeta(sid);
        if (config.unlockAll || sid <= 0) {
            int maxLvl = meta[3 + Math.min(4, Math.max(0, meta[1]))];
            return obj("is_possible", false, "current_style_level", (long) maxLvl, "selectable_max_level", (long) maxLvl, "style_point", 999999L);
        }
        int[] p = store.getCardProgress(sid, meta[0]);
        int curEvo = Math.max(meta[0], Math.min(meta[1], p[0]));
        int maxLvl = Math.max(1, meta[3 + Math.min(4, curEvo)]);
        int curLvl = Math.max(1, Math.min(maxLvl, p[1]));
        return obj("is_possible", curLvl < maxLvl, "current_style_level", (long) curLvl, "selectable_max_level", (long) maxLvl, "style_point", 999999L);
    }

    private JSONObject handleStyleLevelUp(JSONObject req) throws Exception {
        int sid = parseSeriesIdFromUuid(req.optString("d_card_datas_id", ""));
        int targetLvl = (int) req.optLong("style_level", 1);
        if (sid > 0 && !config.unlockAll) {
            int[] meta = lookupSeriesMeta(sid);
            int[] p = store.getCardProgress(sid, meta[0]);
            int curEvo = Math.max(meta[0], Math.min(meta[1], p[0]));
            int maxLvl = Math.max(1, meta[3 + Math.min(4, curEvo)]);
            p[1] = Math.max(p[1], Math.min(maxLvl, targetLvl));
            store.saveCardProgress(sid, p);
            invalidateCardCache();
        }
        return obj("result", true);
    }

    private JSONObject handleCheckEvolution(JSONObject req) throws Exception {
        int sid = parseSeriesIdFromUuid(req.optString("d_card_datas_id", ""));
        int[] meta = lookupSeriesMeta(sid);
        if (config.unlockAll || sid <= 0) {
            int maxLvl = meta[3 + Math.min(4, Math.max(0, meta[1]))];
            return obj("is_possible", false, "user_item_list", new JSONArray(), "required_item_list", new JSONArray(), "next_max_style_level", (long) maxLvl);
        }
        int[] p = store.getCardProgress(sid, meta[0]);
        int curEvo = Math.max(meta[0], Math.min(meta[1], p[0]));
        int nextEvo = Math.min(meta[1], curEvo + 1);
        int curMax = Math.max(1, meta[3 + Math.min(4, curEvo)]);
        int nextMax = Math.max(curMax, meta[3 + Math.min(4, nextEvo)]);
        boolean possible = (curEvo < meta[1]) && (p[1] >= curMax);
        return obj(
            "is_possible", possible,
            "user_item_list", buildTrainingItemPool(),
            "required_item_list", new JSONArray(),
            "next_max_style_level", (long) nextMax
        );
    }

    private JSONObject handleEvolution(JSONObject req) throws Exception {
        int sid = parseSeriesIdFromUuid(req.optString("d_card_datas_id", ""));
        if (sid > 0 && !config.unlockAll) {
            int[] meta = lookupSeriesMeta(sid);
            int[] p = store.getCardProgress(sid, meta[0]);
            if (p[0] < meta[1]) {
                p[0] = p[0] + 1;
                store.saveCardProgress(sid, p);
                invalidateCardCache();
            }
        }
        return obj("result", true);
    }

    private JSONObject handleCheckLimitBreak(JSONObject req) throws Exception {
        int sid = parseSeriesIdFromUuid(req.optString("d_card_datas_id", ""));
        if (config.unlockAll || sid <= 0) {
            return obj("is_possible", false, "current_limit_break_times", 4L, "selectable_limit_break_times", 4L, "user_item_list", new JSONArray(), "required_item_list", new JSONArray());
        }
        int[] meta = lookupSeriesMeta(sid);
        int[] p = store.getCardProgress(sid, meta[0]);
        int lb = Math.max(0, Math.min(4, p[2]));
        return obj(
            "is_possible", lb < 4,
            "current_limit_break_times", (long) lb,
            "selectable_limit_break_times", 4L,
            "user_item_list", buildTrainingItemPool(),
            "required_item_list", new JSONArray()
        );
    }

    private JSONObject handleLimitBreak(JSONObject req) throws Exception {
        int sid = parseSeriesIdFromUuid(req.optString("d_card_datas_id", ""));
        int step = (int) req.optLong("limit_break_step", 1);
        if (sid > 0 && !config.unlockAll) {
            int[] meta = lookupSeriesMeta(sid);
            int[] p = store.getCardProgress(sid, meta[0]);
            p[2] = Math.min(4, Math.max(p[2] + 1, step));
            store.saveCardProgress(sid, p);
            invalidateCardCache();
        }
        return obj("result", true);
    }

    private JSONObject handleCheckSkillLevelUp(JSONObject req) throws Exception {
        int sid = parseSeriesIdFromUuid(req.optString("d_card_datas_id", ""));
        int skillType = req.optInt("skill_type", 1);
        if (config.unlockAll || sid <= 0) {
            return obj("is_possible", false, "current_skill_level", 14L, "selectable_max_level", 14L, "user_item_list", new JSONArray(), "required_item_list", new JSONArray());
        }
        int[] meta = lookupSeriesMeta(sid);
        int[] p = store.getCardProgress(sid, meta[0]);
        int cur = (skillType == 1) ? p[3] : p[4];
        return obj(
            "is_possible", cur < 14,
            "current_skill_level", (long) cur,
            "selectable_max_level", 14L,
            "user_item_list", buildTrainingItemPool(),
            "required_item_list", new JSONArray()
        );
    }

    private JSONObject handleSkillLevelUp(JSONObject req) throws Exception {
        int sid = parseSeriesIdFromUuid(req.optString("d_card_datas_id", ""));
        int skillType = req.optInt("skill_type", 1);
        int target = (int) req.optLong("skill_level", 2);
        if (sid > 0 && !config.unlockAll) {
            int[] meta = lookupSeriesMeta(sid);
            int[] p = store.getCardProgress(sid, meta[0]);
            int idx = (skillType == 1) ? 3 : 4;
            p[idx] = Math.min(14, Math.max(p[idx] + 1, target));
            store.saveCardProgress(sid, p);
            invalidateCardCache();
        }
        return obj("result", true);
    }

    private JSONObject handleRhythmGameSkillLevelUp(JSONObject req) throws Exception {
        int sid = parseSeriesIdFromUuid(req.optString("d_card_datas_id", ""));
        int rgType = req.optInt("rhythm_game_skill_type", 1);
        int target = (int) req.optLong("skill_level", 2);
        if (sid > 0 && !config.unlockAll) {
            int[] meta = lookupSeriesMeta(sid);
            int[] p = store.getCardProgress(sid, meta[0]);
            int idx = (rgType == 1) ? 5 : 6;
            p[idx] = Math.min(14, Math.max(p[idx] + 1, target));
            store.saveCardProgress(sid, p);
            invalidateCardCache();
        }
        return obj("result", true);
    }

    private JSONArray buildTrainingItemPool() throws Exception {
        JSONArray arr = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Items ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    arr.put(obj("item_id", c.getInt(0), "own_num", 9999L));
                }
            } catch (Exception ignored) {}
        }
        return arr;
    }

    // --- Collection: Character Info (with ALL voices & movies opened!) ---
    private JSONObject handleCollectionGetCharacterInfo(JSONObject req) throws Exception {
        int charId = req.optInt("character_id", 1031);
        SQLiteDatabase mdb = store.master();
        JSONObject info = new JSONObject();
        info.put("character_id", charId);
        info.put("name_last", "");
        info.put("name_first", "");
        info.put("latin_alphabet_name_last", "");
        info.put("latin_alphabet_name_first", "");
        info.put("character_voice", "");
        info.put("theme_color", "#ffffff");
        JSONArray cardList = new JSONArray();

        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT NameLast, NameFirst, LatinAlphabetNameLast, LatinAlphabetNameFirst, CharacterVoice, ThemeColor FROM Characters WHERE Id=?",
                new String[]{String.valueOf(charId)})) {
                if (c.moveToFirst()) {
                    info.put("name_last", nonNull(c.getString(0)));
                    info.put("name_first", nonNull(c.getString(1)));
                    info.put("latin_alphabet_name_last", nonNull(c.getString(2)));
                    info.put("latin_alphabet_name_first", nonNull(c.getString(3)));
                    info.put("character_voice", nonNull(c.getString(4)));
                    info.put("theme_color", nonNull(c.getString(5)));
                }
            }

            // Load voices & movies per CardSeriesId
            Map<Integer, JSONArray> voicesMap = new HashMap<>();
            try (Cursor c = mdb.rawQuery("SELECT Id, CardSeriesId, Priority FROM StyleVoices ORDER BY Priority, Id", null)) {
                while (c.moveToNext()) {
                    int sid = c.getInt(1);
                    JSONArray va = voicesMap.get(sid);
                    if (va == null) { va = new JSONArray(); voicesMap.put(sid, va); }
                    JSONObject v = new JSONObject();
                    v.put("voices_id", c.getInt(0));
                    v.put("priority", c.getInt(2));
                    v.put("is_opened", true);
                    va.put(v);
                }
            }
            Map<Integer, JSONArray> moviesMap = new HashMap<>();
            try (Cursor c = mdb.rawQuery("SELECT Id, CardSeriesId, MovieType FROM StyleMovies ORDER BY MovieType, Id", null)) {
                while (c.moveToNext()) {
                    int sid = c.getInt(1);
                    JSONArray ma = moviesMap.get(sid);
                    if (ma == null) { ma = new JSONArray(); moviesMap.put(sid, ma); }
                    JSONObject m = new JSONObject();
                    m.put("movies_id", c.getInt(0));
                    m.put("priority", c.getInt(2));
                    m.put("is_opened", true);
                    ma.put(m);
                }
            }

            List<String> targetCharIds = new ArrayList<>();
            String targetStr = String.valueOf(charId);
            targetCharIds.add(targetStr);
            try (Cursor c = mdb.rawQuery(
                "SELECT Id, ContainedCharacters FROM Characters WHERE ContainedCharacters != ''", null)) {
                while (c.moveToNext()) {
                    String contained = nonNull(c.getString(1));
                    for (String part : contained.split(",")) {
                        if (targetStr.equals(part.trim())) {
                            String gid = String.valueOf(c.getInt(0));
                            if (!targetCharIds.contains(gid)) targetCharIds.add(gid);
                            break;
                        }
                    }
                }
            }

            StringBuilder ph = new StringBuilder();
            for (int i = 0; i < targetCharIds.size(); i++) {
                if (i > 0) ph.append(',');
                ph.append('?');
            }
            String sql = (
                "SELECT d.CardSeriesId, MAX(d.Id) FROM CardDatas d " +
                "INNER JOIN CardSeries s ON d.CardSeriesId = s.Id " +
                "WHERE d.CharactersId IN (?) AND (s.Evolution0Id > 0 OR s.Evolution1Id > 0) AND d.Name != '？？？' " +
                "GROUP BY d.CardSeriesId ORDER BY d.CardSeriesId"
            ).replace("IN (?)", "IN (" + ph.toString() + ")");
            try (Cursor c = mdb.rawQuery(sql, targetCharIds.toArray(new String[0]))) {
                while (c.moveToNext()) {
                    int sid = c.getInt(0);
                    int maxCardId = c.getInt(1);
                    JSONObject co = new JSONObject();
                    co.put("card_datas_id", maxCardId);
                    co.put("voice_list", voicesMap.containsKey(sid) ? voicesMap.get(sid) : new JSONArray());
                    co.put("movie_list", moviesMap.containsKey(sid) ? moviesMap.get(sid) : new JSONArray());
                    cardList.put(co);
                }
            }
        }
        info.put("card_list", cardList);
        return obj("collection_character_info", info);
    }

    private JSONObject handleCollectionGetMusicList() throws Exception {
        JSONArray arr = new JSONArray();
        SQLiteDatabase mdb = store.master();
        Map<Integer, int[]> plays = store.getMusicPlayCounts();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Musics ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    int id = c.getInt(0);
                    int[] pc = plays.get(id);
                    JSONObject m = new JSONObject();
                    m.put("musics_id", id);
                    m.put("is_mastery", true);
                    m.put("play_count", pc != null ? pc[0] : 1);
                    m.put("latest_play_time", pc != null ? ConfigStore.SERVER_DATE_ISO : "0001-01-01T00:00:00Z");
                    arr.put(m);
                }
            }
        }
        return obj("music_info_list", arr);
    }

    private JSONObject handleCollectionSetMusicPlay(JSONObject req) throws Exception {
        int id = req.optInt("musics_id", 0);
        if (id > 0) store.incrementMusicPlay(id);
        return new JSONObject();
    }

    private JSONObject handleCollectionGetStickerList() throws Exception {
        JSONArray arr = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT Id, CategoryType, CategoryName, Name, Text, CharactersId, IsVariant, SeasonId, RequirementText, EditRequirementText " +
                "FROM Stickers ORDER BY Priority, Id", null)) {
                while (c.moveToNext()) {
                    JSONObject s = new JSONObject();
                    s.put("stickers_id", c.getInt(0));
                    s.put("category_type", c.getInt(1));
                    s.put("category_name", c.getInt(2));
                    s.put("name", nonNull(c.getString(3)));
                    s.put("text", nonNull(c.getString(4)));
                    s.put("character_id", c.getInt(5));
                    s.put("is_variant", c.getInt(6));
                    s.put("season_id", c.getInt(7));
                    s.put("requirement_text", nonNull(c.getString(8)));
                    s.put("requirement_num", 1);
                    s.put("requirement_progress", 1);
                    s.put("variant_requirement_text", nonNull(c.getString(9)));
                    s.put("variant_requirement_num", 1);
                    s.put("variant_requirement_progress", 1);
                    s.put("is_owned", true);
                    s.put("is_available_variant", c.getInt(6) != 0);
                    s.put("create_time", ConfigStore.SERVER_DATE_ISO);
                    arr.put(s);
                }
            }
        }
        return obj("sticker_info_list", arr);
    }

    private JSONObject handleCollectionGetEmojiList() throws Exception {
        JSONArray infoList = new JSONArray();
        JSONArray allEmojiIds = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            Map<Integer, JSONArray> byCat = new HashMap<>();
            try (Cursor c = mdb.rawQuery("SELECT Id, Category FROM Emojis ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    int eid = c.getInt(0);
                    int cat = c.getInt(1);
                    allEmojiIds.put(eid);
                    JSONArray ea = byCat.get(cat);
                    if (ea == null) { ea = new JSONArray(); byCat.put(cat, ea); }
                    ea.put(obj("m_emojis_id", String.valueOf(eid)));
                }
            }
            try (Cursor c = mdb.rawQuery("SELECT Id FROM EmojiCategory ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    int catId = c.getInt(0);
                    JSONObject item = new JSONObject();
                    item.put("m_emoji_categories_id", String.valueOf(catId));
                    item.put("is_release", true);
                    item.put("emoji_list", byCat.containsKey(catId) ? byCat.get(catId) : new JSONArray());
                    infoList.put(item);
                }
            }
        }
        return obj("emoji_info_list", infoList, "emoji_list", allEmojiIds, "membership_list", new JSONArray());
    }

    private JSONObject handleCollectionGetGallaryList() throws Exception {
        JSONArray arr = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id, Name FROM Comics ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    arr.put(obj("comics_id", c.getInt(0), "name", nonNull(c.getString(1))));
                }
            }
        }
        return obj("gallary_info_list", arr);
    }

    private JSONObject handleProfileGetInfo() throws Exception {
        JSONObject res = new JSONObject();
        res.put("profile_info", buildProfileInfo());
        res.put("is_own", true);
        res.put("is_mute", false);
        res.put("is_report", false);
        res.put("friend_request_status", 0);
        res.put("circle_invite_status", 0);
        res.put("follow_status", 0);
        return res;
    }

    private JSONObject handleProfileGetFanLevelInfo() throws Exception {
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Characters WHERE IsExistFanLv=1 ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    int charId = c.getInt(0);
                    JSONArray ep = new JSONArray();
                    for (int et = 1; et <= 5; et++) {
                        JSONObject e = new JSONObject();
                        e.put("earn_type", et);
                        e.put("total_point", et == 3 ? 1000L : 0L);
                        e.put("season_point_history_list", new JSONArray());
                        ep.put(e);
                    }
                    JSONObject item = new JSONObject();
                    item.put("character_id", charId);
                    item.put("d_season_fan_level", 10L);
                    item.put("d_season_fan_experience", 6120L);
                    item.put("member_fan_level", (long) store.getEffectiveMemberFanLevel(config));
                    item.put("member_fan_experience", store.getEffectiveMemberFanExp(config));
                    item.put("earn_progress_list", ep);
                    list.put(item);
                }
            }
        }
        JSONObject res = new JSONObject();
        res.put("fan_level_info_list", list);
        res.put("season_id", 10513);
        res.put("season_fanlevel_point_stock", 10000);
        res.put("season_fanlevel_point_stock_limit", 10000);
        return res;
    }

    private JSONObject handleProfileSaveMyDesign(String path, JSONObject req) throws Exception {
        int type = path.contains("icon") ? 2 : req.optInt("my_design_type", 1);
        String id = req.optString("d_profile_my_designs_id", "");
        if (id.isEmpty()) id = String.format("00000000-0000-4000-8%03d-000000000001", type);
        String name = req.optString("my_design_name", "カスタム1");
        String parts = req.optString("my_design_parts_info", "{}");
        boolean isSet = req.optBoolean("is_setting", true);
        store.saveMyDesign(id, type, name, parts, isSet);
        return obj("d_profile_my_designs_id", id);
    }

    private JSONObject handleUserItemGetList() throws Exception {
        JSONArray cats = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            Map<Integer, JSONArray> byCat = new HashMap<>();
            try (Cursor c = mdb.rawQuery("SELECT Id, ItemType, ItemCategory, Rarity FROM Items ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    int id = c.getInt(0);
                    int itype = c.getInt(1);
                    int icat = c.getInt(2);
                    int rar = c.getInt(3);
                    JSONArray arr = byCat.get(icat);
                    if (arr == null) { arr = new JSONArray(); byCat.put(icat, arr); }
                    JSONObject u = new JSONObject();
                    u.put("user_item_id", "item-" + id);
                    u.put("item_id", id);
                    u.put("item_type", itype);
                    u.put("rarity", rar);
                    u.put("item_num", 9999);
                    u.put("limit_date_time", JSONObject.NULL);
                    u.put("resource_file_name", "");
                    arr.put(u);
                }
            }
            for (Map.Entry<Integer, JSONArray> e : byCat.entrySet()) {
                cats.put(obj("item_category", e.getKey(), "user_item_list", e.getValue()));
            }
        }
        return obj("item_category_list", cats);
    }

    protected static String ticksToIso(long ticks) {
        if (ticks <= DOTNET_EPOCH_TICKS) return "2023-04-01T00:00:00Z";
        long ms = (ticks - DOTNET_EPOCH_TICKS) / 10000L;
        if (ms > 253402268399000L) ms = 253402268399000L; // cap safely at 9999-12-30T14:59:59Z
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(ms));
    }

    protected static String nonNull(String s) {
        return s == null ? "" : s;
    }

    protected static JSONObject obj(Object... kv) throws Exception {
        JSONObject o = new JSONObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return o;
    }
}
