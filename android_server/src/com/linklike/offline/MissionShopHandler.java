package com.linklike.offline;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * M3 Missions, Beginner Missions, Chapter Points, Shop, and all 6 Exchanges
 * (SIsCa Store, Petal, GP Prize, Item, Select Ticket, Sticker).
 */
public final class MissionShopHandler {
    private final SaveStore store;
    private final ConfigStore config;

    public MissionShopHandler(SaveStore store, ConfigStore config) {
        this.store = store;
        this.config = config;
    }

    public JSONObject handle(String path, JSONObject req) throws Exception {
        switch (path) {
            case "/v1/mission/get_list":
                return handleMissionGetList();
            case "/v1/mission/receive_common_mission_reward":
                return handleReceiveCommonMissionReward();

            case "/v1/beginner_mission/get_list":
                return handleBeginnerMissionGetList();
            case "/v1/beginner_mission/set_reward": {
                int mid = req.optInt("mission_id", 0);
                if (mid > 0) store.markMissionClaimed("beg_m_" + mid);
                return new JSONObject();
            }
            case "/v1/beginner_mission/set_banner_reward": {
                int mtype = req.optInt("mission_type", 0);
                if (mtype > 0) store.markMissionClaimed("beg_b_" + mtype);
                return new JSONObject();
            }
            case "/v1/beginner_mission/set_reward_all":
                return handleBeginnerMissionSetRewardAll();

            case "/v1/step_up_beginner_mission/get_list":
                return M1ApiHandler.obj("step_up_mission_list", new JSONArray());
            case "/v1/step_up_beginner_mission/set_reward":
                return M1ApiHandler.obj("received_reward_list", new JSONArray());

            case "/v1/chapter/home":
                return handleChapterHome();
            case "/v1/chapter/category_info":
                return handleChapterCategoryInfo(req);
            case "/v1/chapter/get_point_rewards":
                return handleChapterGetPointRewards(req);
            case "/v1/chapter/claim_point_reward":
            case "/v1/chapter/claim_point_rewards":
            case "/v1/chapter/receive_mission_point":
                return M1ApiHandler.obj("result", true, "received_point", 1000, "reward_list", new JSONArray());

            case "/v1/shop/get_list":
                return handleShopGetList();
            case "/v1/shop/check_purchase":
                return M1ApiHandler.obj("is_purchasable", true);

            case "/v1/sisca_store/get_list":
                return handleSiscaStoreGetList();
            case "/v1/sisca_store/set_purchase":
                return handleSiscaStoreSetPurchase(req);

            case "/v1/item_store/get_list":
                return M1ApiHandler.obj("bundle_id", "com.oddno.lovelive", "item_store_list", new JSONArray());

            case "/v1/item_exchange/get_list":
            case "/v1/item_exchange/get_list_new":
                return handleItemExchangeGetList();
            case "/v1/item_exchange/get_limit_break_material_convert_list":
                return M1ApiHandler.obj("convert_limit_break_material_list", new JSONArray());
            case "/v1/item_exchange/set_purchase": {
                int exId = req.optInt("item_exchanges_id", 0);
                long cnt = req.optLong("exchange_num", 1L);
                long total = store.addShopPurchase("item_ex_" + exId, cnt);
                return M1ApiHandler.obj("user_product_item_num", 999L + total, "user_material_item_num", 9999L);
            }
            case "/v1/item_exchange/set_limit_break_material_convert":
                return M1ApiHandler.obj("get_item_list", new JSONArray());

            case "/v1/sticker_exchange/get_list":
                return handleStickerExchangeGetList();
            case "/v1/sticker_exchange/set_purchase": {
                int exId = req.optInt("sticker_exchanges_id", 0);
                store.addShopPurchase("sticker_ex_" + exId, 1L);
                return M1ApiHandler.obj("sticker_point_num", 99999L);
            }

            case "/v1/petal_exchange/get_list":
                return handlePetalExchangeGetList();
            case "/v1/petal_exchange/set_purchase": {
                int sid = req.optInt("card_series_id", 0);
                store.addShopPurchase("petal_ex_" + sid, req.optLong("exchange_num", 1L));
                return M1ApiHandler.obj("result", true);
            }

            case "/v1/gp_prize_exchange/get_list":
                return handleGpPrizeExchangeGetList();
            case "/v1/gp_prize_exchange/set_purchase": {
                int exId = req.optInt("gp_prize_exchanges_id", 0);
                store.addShopPurchase("gp_ex_" + exId, req.optLong("exchange_num", 1L));
                return M1ApiHandler.obj("gp_prize_ticket_id", 3011001, "user_ticket_num", 9999L);
            }

            case "/v1/select_ticket_exchange/get_list":
                return handleSelectTicketExchangeGetList();

            default:
                return null;
        }
    }

    private int maxCommonMissionOrder() {
        SQLiteDatabase mdb = store.master();
        if (mdb == null) return 0;
        try (Cursor c = mdb.rawQuery("SELECT COALESCE(MAX(OrderId), 0) FROM CommonMissions", null)) {
            if (c.moveToFirst()) return c.getInt(0);
        } catch (Exception ignored) {}
        return 0;
    }

    private JSONObject handleMissionGetList() throws Exception {
        int stdStars = store.countTable("StandardQuestStages") * 3;
        int rgStars = computeRhythmStars();
        int recvOrder = config.missionsDefaultCompleted
            ? maxCommonMissionOrder()
            : Integer.parseInt(store.getKv("common_mission_recv_order", "0"));

        JSONObject common = new JSONObject();
        common.put("school_stage_star", stdStars);
        common.put("rhythm_game_star", rgStars);
        common.put("received_order", recvOrder);

        JSONArray groups = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            // Load MissionRewards map keyed by MissionsId
            Map<Integer, JSONArray> rewardMap = new HashMap<>();
            try (Cursor rc = mdb.rawQuery(
                "SELECT MissionsId, RewardCategory, RewardType, ItemsId, RewardNum FROM MissionRewards ORDER BY Id", null)) {
                while (rc.moveToNext()) {
                    int mid = rc.getInt(0);
                    JSONArray ra = rewardMap.get(mid);
                    if (ra == null) { ra = new JSONArray(); rewardMap.put(mid, ra); }
                    ra.put(M1ApiHandler.obj(
                        "reward_type", rc.getInt(1),
                        "item_type", rc.getInt(2),
                        "item_id", rc.getInt(3),
                        "reward_num", rc.getLong(4)
                    ));
                }
            } catch (Exception ignored) {}

            // Build Daily(1), Weekly(2), Main(3) groups from Missions table so Tab 0 (Daily) is immediately active & populated
            int[] stdTypes = new int[]{1, 2, 3};
            String[] stdNames = new String[]{"デイリーミッション", "ウィークリーミッション", "メインミッション"};
            for (int ti = 0; ti < stdTypes.length; ti++) {
                int mType = stdTypes[ti];
                JSONArray mlist = new JSONArray();
                try (Cursor mc = mdb.rawQuery(
                    "SELECT Id, Name, Description, MissionConditionNum, TransitionContentsId FROM Missions WHERE MissionType=? ORDER BY SortOrder, Id",
                    new String[]{String.valueOf(mType)})) {
                    while (mc.moveToNext()) {
                        int mid = mc.getInt(0);
                        long target = Math.max(1L, mc.getLong(3));
                        JSONArray rewards = rewardMap.containsKey(mid) ? rewardMap.get(mid) : defaultRewardArray();
                        JSONObject mi = new JSONObject();
                        mi.put("mission_id", mid);
                        mi.put("name", M1ApiHandler.nonNull(mc.getString(1)));
                        mi.put("description", M1ApiHandler.nonNull(mc.getString(2)));
                        mi.put("condition_achieve_num", target);
                        mi.put("achieved_num", target);
                        mi.put("transition_contents_id", mc.getInt(4));
                        mi.put("is_achieved", true);
                        mi.put("reward_list", rewards);
                        mlist.put(mi);
                    }
                } catch (Exception ignored) {}

                JSONArray achieveRewards = new JSONArray();
                if (mType == 1 || mType == 2) {
                    try (Cursor ac = mdb.rawQuery(
                        "SELECT AchieveMarkNum, RewardType, ItemsId, RewardNum FROM MissionAchieveRewards WHERE MissionType=? ORDER BY SortOrder, Id",
                        new String[]{String.valueOf(mType)})) {
                        while (ac.moveToNext()) {
                            long tNum = ac.getLong(0);
                            JSONArray rList = new JSONArray();
                            rList.put(M1ApiHandler.obj(
                                "reward_type", 2,
                                "item_type", ac.getInt(1),
                                "item_id", ac.getInt(2),
                                "reward_num", ac.getLong(3)
                            ));
                            achieveRewards.put(M1ApiHandler.obj(
                                "achieved_num", tNum,
                                "target_num", tNum,
                                "is_achieved", true,
                                "reward_list", rList
                            ));
                        }
                    } catch (Exception ignored) {}
                }

                if (mlist.length() > 0) {
                    JSONObject g = new JSONObject();
                    g.put("mission_type", mType);
                    g.put("series_name", stdNames[ti]);
                    g.put("series_description", "");
                    g.put("start_date", "2026-01-01T00:00:00Z");
                    g.put("end_date", "2026-12-31T23:59:59Z");
                    g.put("mission_list", mlist);
                    g.put("achieve_reward_list", achieveRewards);
                    groups.put(g);
                }
            }

            // Build Limited(4) groups from EventMissionSeries / EventMissions / EventMissionRewards
            Map<Integer, JSONArray> evRewardMap = new HashMap<>();
            try (Cursor rc = mdb.rawQuery(
                "SELECT EventMissionsId, RewardCategory, RewardType, ItemsId, RewardNum FROM EventMissionRewards ORDER BY SortOrder, Id", null)) {
                while (rc.moveToNext()) {
                    int mid = rc.getInt(0);
                    JSONArray ra = evRewardMap.get(mid);
                    if (ra == null) { ra = new JSONArray(); evRewardMap.put(mid, ra); }
                    ra.put(M1ApiHandler.obj(
                        "reward_type", rc.getInt(1),
                        "item_type", rc.getInt(2),
                        "item_id", rc.getInt(3),
                        "reward_num", rc.getLong(4)
                    ));
                }
            } catch (Exception ignored) {}

            try (Cursor c = mdb.rawQuery(
                "SELECT Id, Name, Description FROM EventMissionSeries ORDER BY Id DESC LIMIT 5", null)) {
                while (c.moveToNext()) {
                    int sid = c.getInt(0);
                    JSONArray mlist = new JSONArray();
                    try (Cursor mc = mdb.rawQuery(
                        "SELECT Id, Name, Description, MissionConditionNum, TransitionContentsId FROM EventMissions WHERE EventMissionSeriesId=? ORDER BY SortOrder, Id LIMIT 30",
                        new String[]{String.valueOf(sid)})) {
                        while (mc.moveToNext()) {
                            int mid = mc.getInt(0);
                            long target = Math.max(1L, mc.getLong(3));
                            JSONArray rewards = evRewardMap.containsKey(mid) ? evRewardMap.get(mid) : defaultRewardArray();
                            JSONObject mi = new JSONObject();
                            mi.put("mission_id", mid);
                            mi.put("name", M1ApiHandler.nonNull(mc.getString(1)));
                            mi.put("description", M1ApiHandler.nonNull(mc.getString(2)));
                            mi.put("condition_achieve_num", target);
                            mi.put("achieved_num", target);
                            mi.put("transition_contents_id", mc.getInt(4));
                            mi.put("is_achieved", true);
                            mi.put("reward_list", rewards);
                            mlist.put(mi);
                        }
                    }
                    if (mlist.length() > 0) {
                        JSONObject g = new JSONObject();
                        g.put("mission_type", 4); // MissionType.Limited
                        g.put("series_name", M1ApiHandler.nonNull(c.getString(1)));
                        g.put("series_description", M1ApiHandler.nonNull(c.getString(2)));
                        g.put("start_date", "2026-01-01T00:00:00Z");
                        g.put("end_date", "2026-12-31T23:59:59Z");
                        g.put("mission_list", mlist);
                        g.put("achieve_reward_list", new JSONArray());
                        groups.put(g);
                    }
                }
            } catch (Exception ignored) {}
        }

        return M1ApiHandler.obj("mission_list", groups, "common_mission_info", common);
    }

    private JSONArray defaultRewardArray() throws Exception {
        JSONArray rewards = new JSONArray();
        rewards.put(M1ApiHandler.obj(
            "reward_type", 2, // MissionRewardType.Items
            "item_type", 3,   // ItemTypeAppResource (SIsCa)
            "item_id", 1002001,
            "reward_num", 100L
        ));
        return rewards;
    }

    private JSONObject handleReceiveCommonMissionReward() throws Exception {
        int totalStars = store.countTable("StandardQuestStages") * 3 + computeRhythmStars();
        int prevOrder = Integer.parseInt(store.getKv("common_mission_recv_order", "0"));
        int maxOrder = prevOrder;
        JSONArray ids = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT Id, ClearConditionNum, OrderId FROM CommonMissions WHERE OrderId>? ORDER BY OrderId",
                new String[]{String.valueOf(prevOrder)})) {
                while (c.moveToNext()) {
                    if (totalStars >= c.getInt(1)) {
                        ids.put(c.getInt(0));
                        maxOrder = c.getInt(2);
                    }
                }
            } catch (Exception ignored) {}
        }
        store.setKv("common_mission_recv_order", String.valueOf(maxOrder));
        store.markMissionClaimed("common_order_" + maxOrder);
        return M1ApiHandler.obj("received_common_mission_ids", ids);
    }

    private JSONObject handleBeginnerMissionGetList() throws Exception {
        JSONArray cats = new JSONArray();
        Set<String> claimed = store.getClaimedMissions();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            int[] types = new int[]{91, 92, 93};
            for (int mType : types) {
                JSONArray mlist = new JSONArray();
                try (Cursor c = mdb.rawQuery(
                    "SELECT Id, MissionConditionNum FROM Missions WHERE MissionType=? ORDER BY SortOrder, Id",
                    new String[]{String.valueOf(mType)})) {
                    while (c.moveToNext()) {
                        int mid = c.getInt(0);
                        long target = Math.max(1L, c.getLong(1));
                        int status = (config.missionsDefaultCompleted || claimed.contains("beg_m_" + mid)) ? 2 : 1; // 1=NotReceived, 2=Completed
                        mlist.put(M1ApiHandler.obj(
                            "mission_id", mid,
                            "achieved_num", target,
                            "status", status
                        ));
                    }
                } catch (Exception ignored) {}
                if (mlist.length() > 0) {
                    cats.put(M1ApiHandler.obj(
                        "mission_type", mType,
                        "is_received", config.missionsDefaultCompleted || claimed.contains("beg_b_" + mType),
                        "mission_list", mlist
                    ));
                }
            }
        }
        return M1ApiHandler.obj("mission_category_list", cats);
    }

    private JSONObject handleBeginnerMissionSetRewardAll() throws Exception {
        JSONArray ids = new JSONArray();
        Set<String> claimed = store.getClaimedMissions();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT Id FROM Missions WHERE MissionType IN (91, 92, 93) ORDER BY MissionType, SortOrder, Id", null)) {
                while (c.moveToNext()) {
                    int mid = c.getInt(0);
                    String k = "beg_m_" + mid;
                    if (!claimed.contains(k)) {
                        store.markMissionClaimed(k);
                        ids.put(mid);
                    }
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("mission_id_list", ids);
    }

    private JSONObject handleChapterHome() throws Exception {
        int chapterId = 10003;
        JSONArray cats = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id FROM Chapters ORDER BY Id DESC LIMIT 1", null)) {
                if (c.moveToFirst()) chapterId = c.getInt(0);
            } catch (Exception ignored) {}
            try (Cursor c = mdb.rawQuery("SELECT CategoryId, LimitPoint FROM ChapterMissionCategorys ORDER BY Id", null)) {
                while (c.moveToNext()) {
                    long lim = c.getLong(1);
                    long cur = lim > 0 ? lim : 3000L;
                    cats.put(M1ApiHandler.obj(
                        "category_id", c.getInt(0),
                        "current_point", cur,
                        "max_point", lim,
                        "is_capped", lim > 0 && cur >= lim
                    ));
                }
            } catch (Exception ignored) {}
        }
        JSONObject rank = M1ApiHandler.obj(
            "current_rank", 6L,
            "current_point", 30000L,
            "is_max_rank", true
        );
        return M1ApiHandler.obj("chapter_id", chapterId, "rank_info", rank, "category_list", cats);
    }

    private JSONObject handleChapterCategoryInfo(JSONObject req) throws Exception {
        int catId = req.optInt("category_id", 1);
        long lim = 3000L;
        JSONArray mlist = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                "SELECT LimitPoint FROM ChapterMissionCategorys WHERE CategoryId=? LIMIT 1",
                new String[]{String.valueOf(catId)})) {
                if (c.moveToFirst()) lim = c.getLong(0);
            } catch (Exception ignored) {}
            try (Cursor c = mdb.rawQuery(
                "SELECT Id, Description, MissionConditionNum FROM ChapterMissions WHERE ChapterMissionCategorysId=? ORDER BY SortOrder, Id",
                new String[]{String.valueOf(catId)})) {
                while (c.moveToNext()) {
                    long num = c.getLong(2);
                    mlist.put(M1ApiHandler.obj(
                        "mission_id", c.getInt(0),
                        "name", M1ApiHandler.nonNull(c.getString(1)),
                        "achieve_num", num,
                        "achieved_num", num,
                        "is_achieved", true,
                        "is_received", true
                    ));
                }
            } catch (Exception ignored) {}
        }
        long cur = lim > 0 ? lim : 3000L;
        JSONObject catInfo = M1ApiHandler.obj(
            "category_id", catId,
            "current_point", cur,
            "max_point", lim,
            "is_capped", lim > 0 && cur >= lim
        );
        return M1ApiHandler.obj("category_info", catInfo, "mission_list", mlist);
    }

    private JSONObject handleChapterGetPointRewards(JSONObject req) throws Exception {
        int chapterId = req.optInt("chapter_id", 10003);
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery(
                    "SELECT Id, ChapterPoint FROM ChapterPointRewards WHERE ChapterId=? ORDER BY ChapterPoint",
                    new String[]{String.valueOf(chapterId)})) {
                while (c.moveToNext()) {
                    long rewardId = c.getLong(0);
                    long reqPt = c.getLong(1);
                    JSONArray rdatas = new JSONArray();
                    try (Cursor dc = mdb.rawQuery(
                            "SELECT Id, RewardType, RewardItemId, RewardNum FROM ChapterPointRewardDetails WHERE ChapterPointRewardsId=? ORDER BY Id",
                            new String[]{String.valueOf(rewardId)})) {
                        while (dc.moveToNext()) {
                            rdatas.put(M1ApiHandler.obj(
                                "chapter_point_reward_datas_id", dc.getLong(0),
                                "item_type", dc.getLong(1),
                                "item_id", dc.getLong(2),
                                "num", dc.getLong(3)
                            ));
                        }
                    } catch (Exception ignored) {}
                    list.put(M1ApiHandler.obj(
                        "chapter_point_rewards_id", rewardId,
                        "required_point", reqPt,
                        "status", 3L,
                        "reward_datas", rdatas
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("point_reward", list);
    }

    private JSONObject handleShopGetList() throws Exception {
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT ShopType, Name, OrderId FROM Shops ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    list.put(M1ApiHandler.obj(
                        "shop_type", c.getInt(0),
                        "name", M1ApiHandler.nonNull(c.getString(1)),
                        "order_id", c.getInt(2),
                        "is_maintenance", false,
                        "is_exist_products", true
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("shop_list", list, "is_convertible_limit_break_material", false);
    }

    private JSONObject handleSiscaStoreGetList() throws Exception {
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id, LimitNum FROM SIsCaStoreDatas ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    int id = c.getInt(0);
                    long lim = c.getLong(1);
                    long bought = store.getShopPurchaseCount("sisca_" + id);
                    long buyable = lim > 0 ? Math.max(1L, lim - bought) : 99L;
                    list.put(M1ApiHandler.obj(
                        "sisca_store_datas_id", id,
                        "own_num", 99L + bought,
                        "buyable_num", buyable,
                        "is_new_item", false,
                        "is_sale", false
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("item_list", list);
    }

    private JSONObject handleSiscaStoreSetPurchase(JSONObject req) throws Exception {
        int id = req.optInt("sisca_store_datas_id", 1);
        long num = req.optLong("purchase_num", 1L);
        long total = store.addShopPurchase("sisca_" + id, num);
        int itemId = 1006001;
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT ItemId FROM SIsCaStoreDatas WHERE Id=?", new String[]{String.valueOf(id)})) {
                if (c.moveToFirst()) itemId = c.getInt(0);
            } catch (Exception ignored) {}
        }
        JSONObject sisca = M1ApiHandler.obj("free", store.getJewelFree(), "paid", store.getJewelPaid());
        JSONObject item = M1ApiHandler.obj(
            "user_item_id", String.format("00000000-0000-4000-a000-%012d", itemId),
            "item_id", itemId,
            "item_num", (int) (99 + total),
            "limit_date_time", JSONObject.NULL
        );
        return M1ApiHandler.obj("sisca_info", sisca, "user_item_info", item);
    }

    private JSONObject handleItemExchangeGetList() throws Exception {
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id, LimitNum FROM ItemExchanges ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    int id = c.getInt(0);
                    long lim = c.getLong(1);
                    long bought = store.getShopPurchaseCount("item_ex_" + id);
                    list.put(M1ApiHandler.obj(
                        "item_exchanges_id", id,
                        "user_product_item_num", 999L + bought,
                        "user_material_item_num", 9999L,
                        "remaining_exchange_num", lim > 0 ? Math.max(1L, lim) : 99L,
                        "is_lock", false
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("item_exchange_list", list, "is_convertible_limit_break_material", false);
    }

    private JSONObject handleStickerExchangeGetList() throws Exception {
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id, LimitNum FROM StickerExchanges ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    list.put(M1ApiHandler.obj(
                        "sticker_exchanges_id", c.getInt(0),
                        "remaining_exchange_num", Math.max(1, c.getInt(1)),
                        "is_having", true
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("sticker_point_num", 99999L, "sticker_exchange_list", list);
    }

    private JSONObject handlePetalExchangeGetList() throws Exception {
        Map<Integer, JSONArray> byChar = new LinkedHashMap<>();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            String sql =
                "SELECT d.CharactersId, d.CardSeriesId, MAX(d.Id) FROM CardDatas d " +
                "INNER JOIN CardSeries s ON d.CardSeriesId = s.Id " +
                "WHERE (s.Evolution0Id > 0 OR s.Evolution1Id > 0) AND d.Name != '？？？' " +
                "GROUP BY d.CardSeriesId ORDER BY d.CharactersId, d.CardSeriesId";
            try (Cursor c = mdb.rawQuery(sql, null)) {
                while (c.moveToNext()) {
                    int charId = c.getInt(0);
                    int seriesId = c.getInt(1);
                    int cardDataId = c.getInt(2);
                    JSONArray arr = byChar.get(charId);
                    if (arr == null) { arr = new JSONArray(); byChar.put(charId, arr); }
                    arr.put(M1ApiHandler.obj(
                        "card_series_id", seriesId,
                        "card_datas_id", cardDataId,
                        "total_num", 10L,
                        "limit_break_times", 4L,
                        "item_num", 99L
                    ));
                }
            } catch (Exception ignored) {}
        }
        JSONArray charList = new JSONArray();
        for (Map.Entry<Integer, JSONArray> e : byChar.entrySet()) {
            charList.put(M1ApiHandler.obj(
                "character_id", e.getKey(),
                "limit_break_exchange_list", e.getValue()
            ));
        }
        return M1ApiHandler.obj("petal_coin_num", 99999L, "character_petal_exchange_list", charList);
    }

    private JSONObject handleGpPrizeExchangeGetList() throws Exception {
        JSONArray list = new JSONArray();
        JSONArray tickets = new JSONArray();
        tickets.put(M1ApiHandler.obj("item_id", 3011001, "user_num", 9999L));
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT Id, LimitNum FROM GpPrizeExchanges ORDER BY OrderId, Id", null)) {
                while (c.moveToNext()) {
                    long lim = c.getLong(1);
                    list.put(M1ApiHandler.obj(
                        "gp_prize_exchanges_id", c.getInt(0),
                        "is_having", true,
                        "remaining_exchange_num", lim > 0 ? lim : 99L
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("user_ticket_list", tickets, "gp_prize_exchange_list", list);
    }

    private JSONObject handleSelectTicketExchangeGetList() throws Exception {
        JSONArray list = new JSONArray();
        SQLiteDatabase mdb = store.master();
        if (mdb != null) {
            try (Cursor c = mdb.rawQuery("SELECT DISTINCT SelectTicketSeriesId FROM SelectTicketExchangeRate ORDER BY SelectTicketSeriesId", null)) {
                while (c.moveToNext()) {
                    list.put(M1ApiHandler.obj(
                        "select_ticket_series_id", c.getInt(0),
                        "user_select_ticket_num", 99L
                    ));
                }
            } catch (Exception ignored) {}
        }
        return M1ApiHandler.obj("select_ticket_exchange_list", list);
    }

    private int computeRhythmStars() {
        int stars = 0;
        try (Cursor c = store.save().rawQuery("SELECT clear_rank FROM rhythm_scores", null)) {
            while (c.moveToNext()) {
                int r = c.getInt(0);
                if (r >= 1) stars += 3;
            }
        } catch (Exception ignored) {}
        return stars;
    }
}
